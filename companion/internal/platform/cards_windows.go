//go:build windows

package platform

import (
	"image"
	"math"
	"runtime"
	"sync"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"

	"github.com/isycat/dittoSPACE/companion/internal/popup"
)

// winCards draws notification cards in borderless layered windows, like
// the tray popup, stacked at the bottom right of the main screen above the
// tray. They never take the keyboard focus. While Windows says the user
// must not be disturbed (a full-screen game or video, a presentation,
// focus assist), cards wait and appear afterwards.
type winCards struct{}

var (
	shell32                      = windows.NewLazySystemDLL("shell32.dll")
	procSHQueryUserNotifState    = shell32.NewProc("SHQueryUserNotificationState")
	procPeekMessageW             = user32.NewProc("PeekMessageW")
	procTranslateMessage         = user32.NewProc("TranslateMessage")
	procDispatchMessageW         = user32.NewProc("DispatchMessageW")
	procMsgWaitForMultipleObject = user32.NewProc("MsgWaitForMultipleObjects")
)

const (
	wsExNoActivate   = 0x08000000
	swShowNoActivate = 4
	wmMouseActivate  = 0x0021
	wmRButtonUp      = 0x0205
	maNoActivate     = 3
	pmRemove         = 1
	qsAllInput       = 0x04FF
	qunsAccepts      = 5 // QUNS_ACCEPTS_NOTIFICATIONS
	maxCards         = 3
	cardMargin       = 12 // from the work area's edge, CSS px
	cardGap          = 8
)

type winMsg struct {
	Hwnd    uintptr
	Message uint32
	WParam  uintptr
	LParam  uintptr
	Time    uint32
	Pt      pt
	Private uint32
}

type cardReq struct {
	t       popup.Toast
	onClick func(string)
	at      time.Time
}

type card struct {
	hwnd     windows.Handle
	t        popup.Toast
	onClick  func(string)
	scale    float64
	pos      pt
	hits     []popup.Hit
	hover    string // button id under the mouse, "" none
	inside   bool
	leave    bool
	deadline time.Time
}

var (
	cardsOnce  sync.Once
	cardCh     = make(chan cardReq, 32)
	cardList   []*card // oldest first; touched only on the card thread
	cardClass  *uint16
	cardHand   uintptr
	cardArrow  uintptr
	cardWindow = map[windows.Handle]*card{}
)

func (winCards) Show(t popup.Toast, onClick func(string)) error {
	cardsOnce.Do(func() { go cardLoop() })
	cardCh <- cardReq{t, onClick, time.Now()}
	return nil
}

// cardsAllowed asks Windows whether notifications may show now.
func cardsAllowed() bool {
	if procSHQueryUserNotifState.Find() != nil {
		return true
	}
	var st uint32
	r, _, _ := procSHQueryUserNotifState.Call(uintptr(unsafe.Pointer(&st)))
	return r != 0 || st == qunsAccepts // on failure, show
}

// cardLoop owns every card window: they are created, painted and closed
// on this one locked thread, which also pumps their messages.
func cardLoop() {
	runtime.LockOSThread()
	cardClass, _ = windows.UTF16PtrFromString("dittoSPACE.Card")
	cardArrow, _, _ = procLoadCursorW.Call(0, idcArrow)
	cardHand, _, _ = procLoadCursorW.Call(0, 32649)
	wc := wndClassEx{WndProc: windows.NewCallback(cardWndProc), ClassName: cardClass, Cursor: windows.Handle(cardArrow)}
	wc.Size = uint32(unsafe.Sizeof(wc))
	procRegisterClassExW.Call(uintptr(unsafe.Pointer(&wc)))

	var held []cardReq
	var m winMsg
	for {
		// Wait up to 100 ms for window messages, then do the bookkeeping.
		procMsgWaitForMultipleObject.Call(0, 0, 0, 100, qsAllInput)
		for {
			r, _, _ := procPeekMessageW.Call(uintptr(unsafe.Pointer(&m)), 0, 0, 0, pmRemove)
			if r == 0 {
				break
			}
			procTranslateMessage.Call(uintptr(unsafe.Pointer(&m)))
			procDispatchMessageW.Call(uintptr(unsafe.Pointer(&m)))
		}
	drain:
		for {
			select {
			case r := <-cardCh:
				held = append(held, r)
			default:
				break drain
			}
		}
		if len(held) > 0 {
			if cardsAllowed() {
				for _, r := range held {
					openCard(r)
				}
				held = held[:0]
			} else {
				keep := held[:0]
				for _, r := range held {
					if !r.t.DropIfHeld {
						keep = append(keep, r)
					}
				}
				held = keep
			}
		}
		now := time.Now()
		for _, c := range append([]*card(nil), cardList...) {
			if !c.inside && now.After(c.deadline) {
				closeCard(c)
			}
		}
	}
}

func primaryWork() (rect, float64) {
	mon, _, _ := procMonitorFromPoint.Call(0, 1) // MONITOR_DEFAULTTOPRIMARY
	mi := monitorInfo{}
	mi.Size = uint32(unsafe.Sizeof(mi))
	procGetMonitorInfoW.Call(mon, uintptr(unsafe.Pointer(&mi)))
	var dx, dy uint32 = 96, 96
	if procGetDpiForMonitor.Find() == nil {
		procGetDpiForMonitor.Call(mon, mdtEffectiveDPI, uintptr(unsafe.Pointer(&dx)), uintptr(unsafe.Pointer(&dy)))
	}
	return mi.Work, float64(dx) / 96
}

func openCard(r cardReq) {
	_, scale := primaryWork()
	c := &card{t: r.t, onClick: r.onClick, scale: scale}
	linger := r.t.Linger
	if linger <= 0 {
		linger = 10 * time.Second
	}
	c.deadline = time.Now().Add(linger)
	h, _, _ := procCreateWindowExW.Call(wsExLayered|wsExToolWindow|wsExTopmost|wsExNoActivate,
		uintptr(unsafe.Pointer(cardClass)), 0, wsPopup, 0, 0, 1, 1, 0, 0, 0, 0)
	if h == 0 {
		return
	}
	c.hwnd = windows.Handle(h)
	cardWindow[c.hwnd] = c
	cardList = append(cardList, c)
	for len(cardList) > maxCards {
		closeCard(cardList[0])
	}
	layoutCards()
	procShowWindow.Call(h, swShowNoActivate)
}

func closeCard(c *card) {
	for i, x := range cardList {
		if x == c {
			cardList = append(cardList[:i], cardList[i+1:]...)
			break
		}
	}
	delete(cardWindow, c.hwnd)
	procDestroyWindow.Call(uintptr(c.hwnd))
	layoutCards()
}

// layoutCards stacks the cards up from the bottom right, newest lowest.
func layoutCards() {
	work, scale := primaryWork()
	sp := int32(math.Round(44 * scale)) // popup shadow padding
	m := int32(math.Round(cardMargin * scale))
	bottom := work.B - m
	for i := len(cardList) - 1; i >= 0; i-- {
		c := cardList[i]
		c.scale = scale
		size := popup.ToastSize(&c.t, popupFonts(), scale)
		top := bottom - int32(size.Y)
		c.pos = pt{work.R - m - int32(size.X) - sp, top - sp}
		c.paint()
		bottom = top - int32(math.Round(cardGap*scale))
	}
}

func (c *card) paint() {
	img, hits := popup.RenderToast(&c.t, c.hover, c.scale, popupFonts())
	c.hits = hits
	st := &popupState{hwnd: c.hwnd, pos: c.pos}
	paintLayered(st, img)
}

func (c *card) hit(x, y int) (popup.Hit, bool) {
	// Buttons first: the card's own area (Row -1) contains them.
	for i := len(c.hits) - 1; i >= 0; i-- {
		if image.Pt(x, y).In(c.hits[i].Rect) {
			return c.hits[i], true
		}
	}
	return popup.Hit{}, false
}

func cardWndProc(hwnd windows.Handle, msg uint32, wp, lp uintptr) uintptr {
	c := cardWindow[hwnd]
	if c == nil {
		r, _, _ := procDefWindowProcW.Call(uintptr(hwnd), uintptr(msg), wp, lp)
		return r
	}
	switch msg {
	case wmMouseActivate:
		return maNoActivate // a click never takes the focus from the game or editor
	case wmMouseMove:
		if !c.leave {
			tme := trackMouseEvent{Flags: tmeLeave, Hwnd: hwnd}
			tme.Size = uint32(unsafe.Sizeof(tme))
			procTrackMouseEvent.Call(uintptr(unsafe.Pointer(&tme)))
			c.leave = true
		}
		h, ok := c.hit(int(int16(lp&0xffff)), int(int16(lp>>16&0xffff)))
		c.inside = ok
		id := ""
		if ok && h.Row >= 0 {
			id = h.Menu
		}
		if id != c.hover {
			c.hover = id
			c.paint()
		}
		return 0
	case wmMouseLeave:
		c.leave, c.inside = false, false
		c.deadline = time.Now().Add(4 * time.Second)
		if c.hover != "" {
			c.hover = ""
			c.paint()
		}
		return 0
	case 0x0020: // WM_SETCURSOR
		if c.inside {
			procSetCursor.Call(cardHand)
			return 1
		}
	case wmLButtonUp:
		h, ok := c.hit(int(int16(lp&0xffff)), int(int16(lp>>16&0xffff)))
		if !ok {
			return 0
		}
		if h.Menu == popup.CloseID {
			closeCard(c)
			return 0
		}
		id := ""
		if h.Row >= 0 {
			id = h.Menu
		}
		cb := c.onClick
		closeCard(c)
		if cb != nil {
			go cb(id)
		}
		return 0
	case wmRButtonUp:
		closeCard(c)
		return 0
	}
	r, _, _ := procDefWindowProcW.Call(uintptr(hwnd), uintptr(msg), wp, lp)
	return r
}

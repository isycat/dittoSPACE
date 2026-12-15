//go:build windows

package platform

import (
	"image"
	"math"
	"os"
	"path/filepath"
	"sync"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"

	"github.com/isycat/dittoSPACE/companion/internal/popup"
)

// winPopup shows the custom-drawn tray popup in a borderless, per-pixel
// alpha (layered) window. It runs on the tray's UI thread: the systray
// message loop dispatches this window's messages too.
type winPopup struct{}

func (winPopup) Supported() bool { return true }

var (
	gdi32                   = windows.NewLazySystemDLL("gdi32.dll")
	shcore                  = windows.NewLazySystemDLL("shcore.dll")
	procRegisterClassExW    = user32.NewProc("RegisterClassExW")
	procCreateWindowExW     = user32.NewProc("CreateWindowExW")
	procDefWindowProcW      = user32.NewProc("DefWindowProcW")
	procDestroyWindow       = user32.NewProc("DestroyWindow")
	procShowWindow          = user32.NewProc("ShowWindow")
	procSetForegroundWindow = user32.NewProc("SetForegroundWindow")
	procGetCursorPos        = user32.NewProc("GetCursorPos")
	procMonitorFromPoint    = user32.NewProc("MonitorFromPoint")
	procGetMonitorInfoW     = user32.NewProc("GetMonitorInfoW")
	procUpdateLayeredWindow = user32.NewProc("UpdateLayeredWindow")
	procGetDC               = user32.NewProc("GetDC")
	procReleaseDC           = user32.NewProc("ReleaseDC")
	procTrackMouseEvent     = user32.NewProc("TrackMouseEvent")
	procLoadCursorW         = user32.NewProc("LoadCursorW")
	procCreateCompatibleDC  = gdi32.NewProc("CreateCompatibleDC")
	procCreateDIBSection    = gdi32.NewProc("CreateDIBSection")
	procSelectObject        = gdi32.NewProc("SelectObject")
	procDeleteObject        = gdi32.NewProc("DeleteObject")
	procDeleteDC            = gdi32.NewProc("DeleteDC")
	procGetDpiForMonitor    = shcore.NewProc("GetDpiForMonitor")
	procPostMessageW        = user32.NewProc("PostMessageW")
	procSetCursor           = user32.NewProc("SetCursor")
)

// wmRefresh asks the popup's own thread to take the newest menus.
const wmRefresh = 0x8000 + 41 // WM_APP + 41

var (
	popRefreshMu sync.Mutex
	popRefresh   *refreshData
)

type refreshData struct {
	main    *popup.Menu
	flyouts map[string]*popup.Menu
}

const (
	wsPopup         = 0x80000000
	wsExLayered     = 0x00080000
	wsExToolWindow  = 0x00000080
	wsExTopmost     = 0x00000008
	wmDestroy       = 0x0002
	wmActivate      = 0x0006
	wmKeyDown       = 0x0100
	wmMouseMove     = 0x0200
	wmLButtonUp     = 0x0202
	wmMouseLeave    = 0x02A3
	vkEscape        = 0x1B
	ulwAlpha        = 0x2
	tmeLeave        = 0x2
	monDefaultNear  = 0x2
	swShow          = 5
	idcArrow        = 32512
	dibRGBColors    = 0
	biRGB           = 0
	acSrcOver       = 0
	acSrcAlpha      = 1
	mdtEffectiveDPI = 0
)

type wndClassEx struct {
	Size, Style                        uint32
	WndProc                            uintptr
	ClsExtra, WndExtra                 int32
	Instance, Icon, Cursor, Background windows.Handle
	MenuName, ClassName                *uint16
	IconSm                             windows.Handle
}

type pt struct{ X, Y int32 }
type sz struct{ CX, CY int32 }
type rect struct{ L, T, R, B int32 }
type monitorInfo struct {
	Size          uint32
	Monitor, Work rect
	Flags         uint32
}
type bitmapInfoHeader struct {
	Size                         uint32
	Width, Height                int32
	Planes, BitCount             uint16
	Compression, SizeImage       uint32
	XPelsPerMeter, YPelsPerMeter int32
	ClrUsed, ClrImportant        uint32
}
type blendFunction struct{ Op, Flags, Alpha, Format byte }
type trackMouseEvent struct {
	Size, Flags uint32
	Hwnd        windows.Handle
	HoverTime   uint32
}

// popupState is the one open popup (there is never more than one).
type popupState struct {
	hwnd    windows.Handle
	scene   popup.Scene
	flyouts map[string]*popup.Menu
	flyW    int
	flyH    int
	scale   float64
	pos     pt
	hits    []popup.Hit
	onClick func(string)
	closed  bool
	leave   bool
}

// popClosedAt is when the last popup closed; a tray click that arrives
// right after (the click that took focus away) must not reopen it.
var popClosedAt time.Time

var popHand uintptr // IDC_HAND, loaded once

var (
	popOnce   sync.Once
	popClass  *uint16
	popCur    *popupState
	popFonts  *popup.Fonts
	popWndCB  uintptr
	popCursor windows.Handle
)

var popFontsMu sync.Mutex

func popupFonts() *popup.Fonts {
	popFontsMu.Lock() // the tray thread and the card thread both draw
	defer popFontsMu.Unlock()
	if popFonts != nil {
		return popFonts
	}
	win := os.Getenv("WINDIR")
	if win == "" {
		win = `C:\Windows`
	}
	sys := filepath.Join(win, "Fonts")
	user := ""
	if la := os.Getenv("LOCALAPPDATA"); la != "" { // user-installed fonts (read only)
		user = filepath.Join(la, "Microsoft", "Windows", "Fonts")
	}
	in := func(names ...string) []string {
		var out []string
		for _, n := range names {
			if user != "" {
				out = append(out, filepath.Join(user, n))
			}
			out = append(out, filepath.Join(sys, n))
		}
		return out
	}
	// The mockup's stacks: "Segoe UI Variable", "Segoe UI" and
	// "JetBrains Mono", "Cascadia Code", Consolas.
	popFonts = popup.LoadFonts(
		in("segoeui.ttf"),
		in("seguisb.ttf"),
		in("JetBrainsMono-Regular.ttf", "CascadiaCode.ttf", "CascadiaMono.ttf", "consola.ttf"),
	)
	if cf, err := popup.LoadColorFont(filepath.Join(sys, "seguiemj.ttf")); err == nil {
		popFonts.Emoji = func(dst *image.RGBA, r image.Rectangle) { cf.Draw(dst, r, '🤖') }
		popFonts.Glyph = cf.Draw
	}
	return popFonts
}

// Refresh replaces the menus of the open popup, if any, in place (e.g. the
// coordinator list arrived). Safe from any goroutine.
func (winPopup) Refresh(main *popup.Menu, flyouts map[string]*popup.Menu) {
	st := popCur
	if st == nil || st.closed {
		return
	}
	popRefreshMu.Lock()
	popRefresh = &refreshData{main, flyouts}
	popRefreshMu.Unlock()
	procPostMessageW.Call(uintptr(st.hwnd), wmRefresh, 0, 0)
}

// applyRefresh runs on the popup's thread. The panel keeps its bottom edge
// where it is and grows or shrinks upwards.
func (st *popupState) applyRefresh() {
	popRefreshMu.Lock()
	r := popRefresh
	popRefresh = nil
	popRefreshMu.Unlock()
	if r == nil {
		return
	}
	oldSize, _, _ := popup.Layout(st.scene.Main, st.flyW, st.flyH, st.scale, st.scene.FlyRight)
	bottom := st.pos.Y + int32(oldSize.Y)
	st.flyouts = r.flyouts
	st.flyW, st.flyH = 0, 0
	for _, f := range r.flyouts {
		st.flyW = max(st.flyW, f.Width)
		st.flyH = max(st.flyH, f.Height())
	}
	openID := ""
	if st.scene.Fly != nil {
		openID = st.scene.Fly.ID
	}
	st.scene.Main, st.scene.Fly = r.main, nil
	st.scene.Hover.Menu, st.scene.Hover.Row = "", -1
	for i, row := range r.main.Rows { // keep an open flyout open on its (maybe moved) row
		if openID != "" && row.Sub == openID && r.flyouts[openID] != nil {
			st.scene.Fly, st.scene.FlyAt = r.flyouts[openID], i
		}
	}
	newSize, _, _ := popup.Layout(st.scene.Main, st.flyW, st.flyH, st.scale, st.scene.FlyRight)
	st.pos.Y = bottom - int32(newSize.Y)
	st.paint()
}

// Show opens the popup near the mouse. Call it from the tray's click
// callback (the UI thread).
func (winPopup) Show(main *popup.Menu, flyouts map[string]*popup.Menu, onClick func(id string)) error {
	if popCur != nil && !popCur.closed {
		closePopup()
		return nil // a second click on the tray icon closes it
	}
	if time.Since(popClosedAt) < 300*time.Millisecond {
		return nil // this click is the one that just closed it
	}
	popOnce.Do(func() {
		popClass, _ = windows.UTF16PtrFromString("dittoSPACE.Popup")
		popWndCB = windows.NewCallback(popupWndProc)
		c, _, _ := procLoadCursorW.Call(0, idcArrow)
		popCursor = windows.Handle(c)
		wc := wndClassEx{WndProc: popWndCB, ClassName: popClass, Cursor: popCursor}
		wc.Size = uint32(unsafe.Sizeof(wc))
		procRegisterClassExW.Call(uintptr(unsafe.Pointer(&wc)))
	})
	var cur pt
	procGetCursorPos.Call(uintptr(unsafe.Pointer(&cur)))
	mon, _, _ := procMonitorFromPoint.Call(uintptr(*(*uint64)(unsafe.Pointer(&cur))), monDefaultNear)
	mi := monitorInfo{}
	mi.Size = uint32(unsafe.Sizeof(mi))
	procGetMonitorInfoW.Call(mon, uintptr(unsafe.Pointer(&mi)))
	var dx, dy uint32 = 96, 96
	if procGetDpiForMonitor.Find() == nil {
		procGetDpiForMonitor.Call(mon, mdtEffectiveDPI, uintptr(unsafe.Pointer(&dx)), uintptr(unsafe.Pointer(&dy)))
	}
	scale := float64(dx) / 96

	st := &popupState{flyouts: flyouts, scale: scale, onClick: onClick}
	st.scene.Main = main
	st.scene.Hover.Row = -1
	for _, f := range flyouts {
		st.flyW = max(st.flyW, f.Width)
		st.flyH = max(st.flyH, f.Height())
	}
	// Flyouts open on the left (the tray is usually at the right); on the
	// right only when the left side would leave the work area.
	pwGuess := int32(math.Round(float64(main.Width) * scale))
	flyGuess := int32(math.Round(float64(st.flyW+12) * scale))
	st.scene.FlyRight = cur.X-pwGuess/2-flyGuess < mi.Work.L
	size, mainR, _ := popup.Layout(main, st.flyW, st.flyH, scale, st.scene.FlyRight)

	// Main panel: its bottom sits just above the taskbar (or the mouse),
	// horizontally centred on the mouse, kept inside the work area.
	m := int32(math.Round(8 * scale))
	pw, ph := int32(mainR.Dx()), int32(mainR.Dy())
	left := cur.X - pw/2
	bottom := cur.Y - m
	if bottom > mi.Work.B-m {
		bottom = mi.Work.B - m
	}
	if left+pw > mi.Work.R-m {
		left = mi.Work.R - m - pw
	}
	if left < mi.Work.L+m {
		left = mi.Work.L + m
	}
	top := bottom - ph
	if top < mi.Work.T+m {
		top = mi.Work.T + m
	}
	st.pos = pt{left - int32(mainR.Min.X), top - int32(mainR.Min.Y)}

	h, _, err := procCreateWindowExW.Call(wsExLayered|wsExToolWindow|wsExTopmost,
		uintptr(unsafe.Pointer(popClass)), 0, wsPopup,
		uintptr(st.pos.X), uintptr(st.pos.Y), uintptr(size.X), uintptr(size.Y), 0, 0, 0, 0)
	if h == 0 {
		return err
	}
	st.hwnd = windows.Handle(h)
	popCur = st
	st.paint()
	procShowWindow.Call(h, swShow)
	procSetForegroundWindow.Call(h)
	return nil
}

func closePopup() {
	st := popCur
	if st == nil || st.closed {
		return
	}
	st.closed = true
	popClosedAt = time.Now()
	procDestroyWindow.Call(uintptr(st.hwnd))
}

func (st *popupState) paint() {
	img, hits := popup.Render(&st.scene, st.flyW, st.flyH, st.scale, popupFonts())
	st.hits = hits
	paintLayered(st, img)
}

// paintLayered puts img (premultiplied RGBA) into the layered window
// st.hwnd at st.pos.
func paintLayered(st *popupState, img *image.RGBA) {
	w, h := img.Bounds().Dx(), img.Bounds().Dy()
	screen, _, _ := procGetDC.Call(0)
	defer procReleaseDC.Call(0, screen)
	mem, _, _ := procCreateCompatibleDC.Call(screen)
	defer procDeleteDC.Call(mem)
	bi := bitmapInfoHeader{Width: int32(w), Height: -int32(h), Planes: 1, BitCount: 32, Compression: biRGB}
	bi.Size = uint32(unsafe.Sizeof(bi))
	var bits unsafe.Pointer
	bmp, _, _ := procCreateDIBSection.Call(mem, uintptr(unsafe.Pointer(&bi)), dibRGBColors, uintptr(unsafe.Pointer(&bits)), 0, 0)
	if bmp == 0 {
		return
	}
	defer procDeleteObject.Call(bmp)
	old, _, _ := procSelectObject.Call(mem, bmp)
	defer procSelectObject.Call(mem, old)
	dst := unsafe.Slice((*byte)(bits), w*h*4)
	src := img.Pix // premultiplied RGBA -> premultiplied BGRA
	for i := 0; i+3 < len(src) && i+3 < len(dst); i += 4 {
		dst[i], dst[i+1], dst[i+2], dst[i+3] = src[i+2], src[i+1], src[i], src[i+3]
	}
	size := sz{int32(w), int32(h)}
	zero := pt{}
	bl := blendFunction{acSrcOver, 0, 255, acSrcAlpha}
	procUpdateLayeredWindow.Call(uintptr(st.hwnd), screen, uintptr(unsafe.Pointer(&st.pos)), uintptr(unsafe.Pointer(&size)),
		mem, uintptr(unsafe.Pointer(&zero)), 0, uintptr(unsafe.Pointer(&bl)), ulwAlpha)
}

func (st *popupState) hit(x, y int) (popup.Hit, bool) {
	for _, h := range st.hits {
		if image.Pt(x, y).In(h.Rect) {
			return h, true
		}
	}
	return popup.Hit{}, false
}

func (st *popupState) row(h popup.Hit) popup.Row {
	m := st.scene.Main
	if h.Menu != m.ID {
		m = st.flyouts[h.Menu]
	}
	return m.Rows[h.Row]
}

func popupWndProc(hwnd windows.Handle, msg uint32, wp, lp uintptr) uintptr {
	st := popCur
	if st == nil || st.hwnd != hwnd {
		r, _, _ := procDefWindowProcW.Call(uintptr(hwnd), uintptr(msg), wp, lp)
		return r
	}
	switch msg {
	case wmMouseMove:
		if !st.leave {
			tme := trackMouseEvent{Flags: tmeLeave, Hwnd: hwnd}
			tme.Size = uint32(unsafe.Sizeof(tme))
			procTrackMouseEvent.Call(uintptr(unsafe.Pointer(&tme)))
			st.leave = true
		}
		x, y := int(int16(lp&0xffff)), int(int16(lp>>16&0xffff))
		h, ok := st.hit(x, y)
		menu, row := "", -1
		if ok {
			menu, row = h.Menu, h.Row
		}
		changed := menu != st.scene.Hover.Menu || row != st.scene.Hover.Row
		st.scene.Hover.Menu, st.scene.Hover.Row = menu, row
		if ok && h.Menu == st.scene.Main.ID {
			r := st.row(h)
			if fly := st.flyouts[r.Sub]; r.Sub != "" && fly != nil {
				if st.scene.Fly != fly {
					st.scene.Fly, st.scene.FlyAt, changed = fly, h.Row, true
				}
			} else if st.scene.Fly != nil {
				st.scene.Fly, changed = nil, true
			}
		}
		if changed {
			st.paint()
		}
		return 0
	case wmMouseLeave:
		st.leave = false
		if st.scene.Hover.Row != -1 {
			st.scene.Hover.Menu, st.scene.Hover.Row = "", -1
			st.paint()
		}
		return 0
	case wmLButtonUp:
		x, y := int(int16(lp&0xffff)), int(int16(lp>>16&0xffff))
		h, ok := st.hit(x, y)
		if !ok {
			closePopup()
			return 0
		}
		r := st.row(h)
		if r.ID == "" || (r.Sub != "" && h.Menu == st.scene.Main.ID) {
			return 0 // opening a flyout is a hover, not a click
		}
		id, cb := r.ID, st.onClick
		closePopup()
		if cb != nil {
			go cb(id)
		}
		return 0
	case 0x0020: // WM_SETCURSOR: a pointer over the header, which opens dittoSPACE
		if st.scene.Hover.Menu == st.scene.Main.ID && st.scene.Hover.Row >= 0 &&
			st.scene.Hover.Row < len(st.scene.Main.Rows) && st.scene.Main.Rows[st.scene.Hover.Row].Kind == popup.Header {
			if popHand == 0 {
				c, _, _ := procLoadCursorW.Call(0, 32649) // IDC_HAND
				popHand = c
			}
			procSetCursor.Call(popHand)
			return 1
		}
	case wmRefresh:
		st.applyRefresh()
		return 0
	case wmKeyDown:
		if wp == vkEscape {
			closePopup()
		}
		return 0
	case wmActivate:
		if wp&0xffff == 0 { // WA_INACTIVE: clicked elsewhere
			closePopup()
		}
	case wmDestroy:
		if popCur == st {
			st.closed = true
		}
		return 0
	}
	r, _, _ := procDefWindowProcW.Call(uintptr(hwnd), uintptr(msg), wp, lp)
	return r
}

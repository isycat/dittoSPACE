//go:build windows

package platform

import (
	"os"
	"os/exec"
	"path/filepath"
	"syscall"

	"golang.org/x/sys/windows/registry"
)

// AppID is the companion's AppUserModelID; toasts show its name and icon.
const AppID = "dittoSPACE.Companion"

type winNotifier struct{}

// Register writes HKCU\Software\Classes\AppUserModelId\dittoSPACE.Companion
// with DisplayName and IconUri, so toasts sent under that AppID show
// "dittoSPACE" and the [ ] mark instead of "Windows PowerShell". The icon
// file lives in ~/.dittospace (never AppData).
// [I] registry-registered AUMID for an unpackaged app; check on the local machine.
func (winNotifier) Register(name string, icon []byte) error {
	dir, err := DataDir()
	if err != nil {
		return err
	}
	ip := filepath.Join(dir, "dittospace.png")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	if err := os.WriteFile(ip, icon, 0o644); err != nil {
		return err
	}
	k, _, err := registry.CreateKey(registry.CURRENT_USER, `Software\Classes\AppUserModelId\`+AppID, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer k.Close()
	if err := k.SetStringValue("DisplayName", name); err != nil {
		return err
	}
	return k.SetStringValue("IconUri", ip)
}

// Toast uses the WinRT toast API through PowerShell. Title and body travel in
// environment variables, never in the script text, so they cannot inject
// PowerShell.
// [V] https://learn.microsoft.com/en-us/windows/apps/design/shell/tiles-and-notifications/send-local-toast-other-apps
func (winNotifier) Toast(title, body string) error {
	const script = `
$ErrorActionPreference = 'Stop'
[Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null
$t = [Windows.UI.Notifications.ToastNotificationManager]::GetTemplateContent([Windows.UI.Notifications.ToastTemplateType]::ToastText02)
$n = $t.GetElementsByTagName('text')
$n.Item(0).AppendChild($t.CreateTextNode($env:DSP_TOAST_TITLE)) | Out-Null
$n.Item(1).AppendChild($t.CreateTextNode($env:DSP_TOAST_BODY)) | Out-Null
$app = $env:DSP_TOAST_APPID
[Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier($app).Show([Windows.UI.Notifications.ToastNotification]::new($t))
`
	c := exec.Command("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", script)
	c.Env = append(os.Environ(), "DSP_TOAST_TITLE="+title, "DSP_TOAST_BODY="+body, "DSP_TOAST_APPID="+AppID)
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
	return c.Start()
}

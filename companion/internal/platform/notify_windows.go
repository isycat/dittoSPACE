//go:build windows

package platform

import (
	"os"
	"os/exec"
	"syscall"
)

type winNotifier struct{}

// winNotifier uses the WinRT toast API through PowerShell. Title and body travel in
// environment variables, never in the script text, so they cannot inject
// PowerShell. The AppID is PowerShell's own, so toasts show under
// "Windows PowerShell" until the installer registers an AppUserModelID for
// the companion [I: polish for the installer step].
// [V] https://learn.microsoft.com/en-us/windows/apps/design/shell/tiles-and-notifications/send-local-toast-other-apps
func (winNotifier) Toast(title, body string) error {
	const script = `
$ErrorActionPreference = 'Stop'
[Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null
$t = [Windows.UI.Notifications.ToastNotificationManager]::GetTemplateContent([Windows.UI.Notifications.ToastTemplateType]::ToastText02)
$n = $t.GetElementsByTagName('text')
$n.Item(0).AppendChild($t.CreateTextNode($env:DSP_TOAST_TITLE)) | Out-Null
$n.Item(1).AppendChild($t.CreateTextNode($env:DSP_TOAST_BODY)) | Out-Null
$app = '{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\WindowsPowerShell\v1.0\powershell.exe'
[Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier($app).Show([Windows.UI.Notifications.ToastNotification]::new($t))
`
	c := exec.Command("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", script)
	c.Env = append(os.Environ(), "DSP_TOAST_TITLE="+title, "DSP_TOAST_BODY="+body)
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
	return c.Start()
}

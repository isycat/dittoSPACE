package platform

import "testing"

func TestValidateWebURL(t *testing.T) {
	ok := []string{
		"https://dittospace.example",
		"https://dittospace.example/pair?device=pc-1",
		"http://localhost:8080/pair",
		"http://127.0.0.1:9000/cb",
		"http://[::1]:8080/",
	}
	for _, u := range ok {
		if err := ValidateWebURL(u); err != nil {
			t.Fatalf("expected valid URL %q, got %v", u, err)
		}
	}
	bad := []string{
		"",
		"http://evil.example/pair",
		"file:///C:/Windows/System32/calc.exe",
		"ms-msdt:/id PCWDiagnostic",
		"javascript:alert(1)",
		"https://user:pass@dittospace.example/",
		"https://dittospace.example/\r\nx",
		`\\evil.example\share\payload.exe`,
	}
	for _, u := range bad {
		if err := ValidateWebURL(u); err == nil {
			t.Fatalf("expected invalid URL %q to be rejected", u)
		}
	}
}

func TestValidateOpenTarget(t *testing.T) {
	ok := []string{
		"https://dittospace.example/chat",
		"http://localhost:8080",
		`C:\Users\alice\.dittospace\companion.yaml`,
		`C:\Users\alice\.dittospace\logs`,
		"/home/alice/.dittospace/companion.yaml",
		"/home/alice/.dittospace/logs",
	}
	for _, target := range ok {
		if err := ValidateOpenTarget(target); err != nil {
			t.Fatalf("expected allowed open target %q, got %v", target, err)
		}
	}
	bad := []string{
		"",
		`\\attacker\share\evil.exe`,
		`\\attacker\share\notes.txt`,
		"//attacker/share/file",
		"file:///C:/Windows/System32/calc.exe",
		"smb://attacker/share/a",
		"ms-msdt:/id PCWDiagnostic",
		"http://remote.example/x",
		`C:\Windows\System32\calc.exe`,
		`C:\temp\run.bat`,
		`C:\temp\run.cmd`,
		`C:\temp\run.ps1`,
		`C:\temp\run.vbs`,
		`C:\temp\run.lnk`,
		"/tmp/run.sh",
		"/home/alice/.local/share/applications/evil.desktop",
		"relative/file.txt",
		"calc.exe",
	}
	for _, target := range bad {
		if err := ValidateOpenTarget(target); err == nil {
			t.Fatalf("expected dangerous open target %q to be rejected", target)
		}
	}
}

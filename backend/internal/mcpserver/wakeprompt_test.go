package mcpserver

import (
	"os"
	"strings"
	"testing"
)

// The saved wake task prompt exists once in code and is copied into the
// skill and the onboarding prompt; they must not drift.
func TestWakePromptCopiesMatch(t *testing.T) {
	for _, f := range []string{"../../../integrations/skills/dittospace/SKILL.md", "../../../docs/onboarding-prompt.md"} {
		b, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(string(b), WakeTaskPrompt) {
			t.Errorf("%s lacks the current WakeTaskPrompt", f)
		}
	}
	if strings.Contains(WakeTaskPrompt, "Call the dittoSPACE inbox_read") {
		t.Error("the run must only relay: the coordinator acks")
	}
}

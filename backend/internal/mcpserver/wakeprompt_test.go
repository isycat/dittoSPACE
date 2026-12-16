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
		if !strings.Contains(string(b), WakeTaskPromptTemplate) {
			t.Errorf("%s lacks the current WakeTaskPromptTemplate", f)
		}
	}
	if strings.Contains(WakeTaskPromptTemplate, "Call the dittoSPACE inbox_read") {
		t.Error("the run must only relay: the coordinator acks")
	}
}

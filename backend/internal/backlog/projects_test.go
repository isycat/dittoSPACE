package backlog

import "testing"

func TestCloseProject(t *testing.T) {
	ps := []Project{{Key: "CAD", ID: "dittocad", Name: "dittoCAD"}, {Key: "COMPOST", ID: "compost", Name: "compost"}}
	for name, want := range map[string]string{"dittcad": "dittocad", "dittoCAD": "dittocad", "compst": "compost", "dittokad": "dittocad"} {
		if p, ok := CloseProject(ps, name); !ok || p.ID != want {
			t.Errorf("%s: got %v %v, want %s", name, p.ID, ok, want)
		}
	}
	for _, name := range []string{"moonshine", "ditto3d-x", "ab"} {
		if p, ok := CloseProject(ps, name); ok {
			t.Errorf("%s: unexpected match %s", name, p.ID)
		}
	}
}

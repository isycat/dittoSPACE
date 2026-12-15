package backlog

import "testing"

func TestCloseProject(t *testing.T) {
	ps := []Project{{Key: "CAD", ID: "examplecad", Name: "exampleCAD"}, {Key: "LIBRARY", ID: "library", Name: "library"}}
	for name, want := range map[string]string{"dittcad": "examplecad", "exampleCAD": "examplecad", "compst": "library", "dittokad": "examplecad"} {
		if p, ok := CloseProject(ps, name); !ok || p.ID != want {
			t.Errorf("%s: got %v %v, want %s", name, p.ID, ok, want)
		}
	}
	for _, name := range []string{"examplemesh", "example3d-x", "ab"} {
		if p, ok := CloseProject(ps, name); ok {
			t.Errorf("%s: unexpected match %s", name, p.ID)
		}
	}
}

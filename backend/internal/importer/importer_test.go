package importer

import (
	"bytes"
	"flag"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

var update = flag.Bool("update", false, "rewrite the golden files")

func run(t *testing.T, name string, o Options) *Result {
	t.Helper()
	src, err := os.ReadFile(filepath.Join("testdata", name))
	if err != nil {
		t.Fatal(err)
	}
	tree, _ := os.ReadFile("testdata/tree.txt")
	o.Tree = strings.Split(string(tree), "\n")
	o.Now = time.Date(2026, 12, 15, 13, 0, 0, 0, time.UTC)
	o.Ref = "0123456789abcdef0123456789abcdef01234567"
	res, err := Import(src, o)
	if err != nil {
		t.Fatal(err)
	}
	return res
}

// golden compares every item file and the report with testdata/<name>.golden.
func golden(t *testing.T, name string, res *Result) {
	t.Helper()
	var b bytes.Buffer
	for _, it := range res.Items {
		b.WriteString("==> " + it.Path + "\n")
		b.Write(it.Data)
	}
	b.WriteString("==> report\n")
	enc := yaml.NewEncoder(&b)
	enc.SetIndent(2)
	if err := enc.Encode(res.Report); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join("testdata", name+".golden")
	if *update {
		if err := os.WriteFile(path, b.Bytes(), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	want, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("%v (run go test -update)", err)
	}
	if !bytes.Equal(b.Bytes(), want) {
		t.Errorf("output differs from %s (run go test ./internal/importer -update and review the diff)", path)
	}
}

func everyItemLoads(t *testing.T, res *Result) {
	t.Helper()
	for _, it := range res.Items {
		if _, err := gitstore.ParseItem(it.Data); err != nil {
			t.Errorf("%s does not load in gitstore: %v", it.Path, err)
		}
	}
}

func TestCADGolden(t *testing.T) {
	res := run(t, "cad.md", Options{Actor: "erin", Project: "democad", Repo: "example/demoCAD"})
	golden(t, "cad", res)
	everyItemLoads(t, res)
	r := res.Report
	if r.Format != "cad" || r.Items != 5 {
		t.Fatalf("format %s items %d, want cad 5", r.Format, r.Items)
	}
	if r.RoundTrip.Identical != r.RoundTrip.Checked {
		t.Errorf("round trip differences: %+v", r.RoundTrip.Differences)
	}
	if r.UnmappedEnum["risk"]["wobbly"] != 1 {
		t.Errorf("risk value outside the enum not reported: %v", r.UnmappedEnum)
	}
	byID := map[string]string{}
	for _, it := range res.Items {
		byID[it.ID] = string(it.Data)
	}
	for id, want := range map[string][]string{
		"KB-01":  {"state: in_progress", "difficulty: D4", "model: opus", "risk: [kernel, pc]", "thread: Remove fillet refusals", "## Log (imported)", "label: kernel/src/boolean/Fillet.kt", "/commit/2186fc5"},
		"KB-2":   {"state: review", "tags:\n  - verify", "thread: queued for \"Fillet thread\" (after KB-01)", "## Complexity"},
		"BR-03":  {"kind: bug", "waiting: owner", "/commit/a1b2c3d"},
		"BR-04":  {"fieldline: Opus, P2, open", "state: backlog"},
		"OWN-01": {"area: own", "state: done"},
	} {
		for _, w := range want {
			if !strings.Contains(byID[id], w) {
				t.Errorf("%s: missing %q", id, w)
			}
		}
	}
	// Tracing.kt is in two folders: ambiguous, so no link.
	if strings.Contains(byID["KB-01"], "Tracing.kt") && strings.Contains(byID["KB-01"], "label: kernel/src/geometry/Tracing.kt") {
		t.Error("ambiguous base name resolved to a link")
	}
}

func TestYAMLGolden(t *testing.T) {
	res := run(t, "yaml.md", Options{Actor: "erin", Project: "democode", Repo: "example/demoCODE"})
	golden(t, "yaml", res)
	everyItemLoads(t, res)
	r := res.Report
	if r.Format != "yaml" || r.Rows != 6 || r.Items != 5 {
		t.Fatalf("format %s rows %d items %d, want yaml 6 5", r.Format, r.Rows, r.Items)
	}
	if r.BlockError == "" {
		t.Error("whole-block YAML error not reported")
	}
	if len(r.Lenient) != 2 { // IDE-9 (stray quote), IDE-NATIVE-START-c (": " in status)
		t.Errorf("lenient rows %+v, want 2", r.Lenient)
	}
	if len(r.Skipped) != 1 || r.Skipped[0].ID != "IDE-10" {
		t.Errorf("duplicate id not skipped: %+v", r.Skipped)
	}
	if r.RoundTrip.Identical != r.RoundTrip.Checked {
		t.Errorf("round trip differences: %+v", r.RoundTrip.Differences)
	}
	if r.NonNumericIDs != 1 || r.Renumbered != nil {
		t.Errorf("non-numeric %d renumbered %v", r.NonNumericIDs, r.Renumbered)
	}
	if len(r.DepsUnresolved) != 1 || r.DepsUnresolved[0].Msg != "GATE-KLIBS" {
		t.Errorf("deps unresolved %+v", r.DepsUnresolved)
	}
	byID := map[string]string{}
	for _, it := range res.Items {
		byID[it.ID] = string(it.Data)
	}
	for id, want := range map[string][]string{
		"IDE-10":             {"id: IDE-9", "id: IDE-NATIVE-START-c", "label: ditto-ide-csv/src/CellFilter.kt", "done_when: 100 k rows filtered in under 1 s."},
		"IDE-9":              {"told the file's path", "owner: unassigned"},
		"IDE-NATIVE-START-c": {"state: in_progress", "/commit/1234567", "/commit/a2968caca", "imported status: in-progress (owner: native start thread 12-11)"},
		"IDE-11":             {"kind: bug", "delivery: built", "priority: P5", "difficulty: x", "model: Opus", "needs: the owner's go-ahead", "## Blocked", "## Owner", "## Risk"},
		"IDE-12":             {"state: backlog"},
	} {
		for _, w := range want {
			if !strings.Contains(byID[id], w) {
				t.Errorf("%s: missing %q", id, w)
			}
		}
	}
}

func TestRenumber(t *testing.T) {
	res := run(t, "yaml.md", Options{Actor: "erin", Project: "democode", Repo: "example/demoCODE", Renumber: true})
	r := res.Report
	if r.Renumbered["IDE-NATIVE-START-c"] != "IDE-13" {
		t.Fatalf("renumbered %v, want IDE-NATIVE-START-c → IDE-13", r.Renumbered)
	}
	for _, it := range res.Items {
		if it.ID == "IDE-10" && !strings.Contains(string(it.Data), "id: IDE-13") {
			t.Error("dependency on a renumbered id not rewritten")
		}
	}
	if r.RoundTrip.Identical != r.RoundTrip.Checked {
		t.Errorf("round trip differences: %+v", r.RoundTrip.Differences)
	}
}

func TestStatusWord(t *testing.T) {
	for raw, want := range map[string]string{
		"open": "open", "in progress": "in-progress", "in-progress (owner: x)": "in-progress",
		"built (541bb48, installed)": "built", "done (not reproduced, 12-10)": "done", "Blocked-owner": "blocked-owner",
	} {
		if got := statusWord(raw); got != want {
			t.Errorf("statusWord(%q) = %q, want %q", raw, got, want)
		}
	}
}

func TestProseGolden(t *testing.T) {
	res := run(t, "prose.md", Options{Actor: "erin", Project: "demo", Key: "DEMO", Format: "prose", Repo: "example/demo"})
	golden(t, "prose", res)
	everyItemLoads(t, res)
	r := res.Report
	if r.Items != 3 || r.ByState["done"] != 1 || r.RoundTrip.Identical != 3 {
		t.Fatalf("items %d states %v round trip %+v", r.Items, r.ByState, r.RoundTrip)
	}
	res = run(t, "prose-bullets.md", Options{Actor: "erin", Project: "demo", Key: "DEMO", Format: "prose", Repo: "example/demo"})
	golden(t, "prose-bullets", res)
	if res.Report.Items != 2 || res.Report.RoundTrip.Identical != 2 || res.Items[0].ID != "DEMO-1" ||
		!strings.Contains(string(res.Items[0].Data), "title: Hotkey config\n") {
		t.Fatalf("bullets: %+v", res.Report)
	}
}

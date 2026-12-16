// Command import-backlog is a dry run of the legacy backlog import (spec §9):
// it reads one project's docs/backlog.md and writes the dittoSPACE item files
// and the import report to a local folder. It never writes to the source repo
// and never commits anything; committing an import is the owner's Commit
// button on the Import page (spec §9 step 5).
//
//	go run ./cmd/import-backlog -project examplecad -repo example/exampleCAD \
//	    -ref <sha> -in backlog.md -tree tree.txt -out /tmp/import
//
// -tree is the repo's file list at -ref (git ls-tree -r --name-only <ref>),
// used to turn file mentions into code links. Without it no code links are made.
package main

import (
	"bufio"
	"bytes"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"time"

	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/backend/internal/importer"
)

func main() {
	var o importer.Options
	var in, treeFile, out, now string
	flag.StringVar(&o.Project, "project", "", "dittoSPACE project key (examplecad, examplecode, examplemesh)")
	flag.StringVar(&o.Format, "format", "", "cad, yaml or prose (default: detect cad or yaml)")
	flag.StringVar(&o.Key, "key", "", "project key for new ids (prose format)")
	flag.StringVar(&o.Repo, "repo", "", "owner/name of the source repo, for links")
	flag.StringVar(&o.Ref, "ref", "", "commit the backlog was read at")
	flag.StringVar(&o.Path, "path", "docs/backlog.md", "path of the backlog in the repo")
	flag.StringVar(&o.Actor, "actor", "", "member id recorded as importer (required)")
	flag.BoolVar(&o.Renumber, "renumber", false, "give non-numeric ids new <PREFIX>-<n> numbers (spec §9 R23)")
	flag.StringVar(&in, "in", "", "backlog file")
	flag.StringVar(&treeFile, "tree", "", "file list of the repo at -ref, one path per line")
	flag.StringVar(&out, "out", "", "output folder (items/<project>/ and imports/<project>/ go under it)")
	flag.StringVar(&now, "now", "", "import time, RFC 3339 (default: now)")
	flag.Parse()
	if o.Project == "" || in == "" || out == "" || o.Actor == "" {
		flag.Usage()
		os.Exit(2)
	}
	o.Now = time.Now().UTC()
	if now != "" {
		t, err := time.Parse(time.RFC3339, now)
		if err != nil {
			fail(err)
		}
		o.Now = t
	}
	src, err := os.ReadFile(in)
	if err != nil {
		fail(err)
	}
	if treeFile != "" {
		f, err := os.Open(treeFile)
		if err != nil {
			fail(err)
		}
		sc := bufio.NewScanner(f)
		for sc.Scan() {
			o.Tree = append(o.Tree, sc.Text())
		}
		f.Close()
	}
	res, err := importer.Import(src, o)
	if err != nil {
		fail(err)
	}
	for _, it := range res.Items {
		write(filepath.Join(out, it.Path), it.Data)
	}
	date := o.Now.Format("2006-01-02")
	var rb bytes.Buffer
	enc := yaml.NewEncoder(&rb)
	enc.SetIndent(2)
	if err := enc.Encode(res.Report); err != nil {
		fail(err)
	}
	write(filepath.Join(out, "imports", o.Project, "report-"+date+".yaml"), rb.Bytes())
	write(filepath.Join(out, "imports", o.Project, "backlog-"+date+".md"), src)

	r := res.Report
	fmt.Printf("%s: %d rows → %d items; round trip %d/%d identical, %d differences\n",
		r.Project, r.Rows, r.Items, r.RoundTrip.Identical, r.RoundTrip.Checked, len(r.RoundTrip.Differences))
	fmt.Printf("  states %v\n  priorities %v\n", sorted(r.ByState), sorted(r.ByPriority))
	if r.BlockError != "" {
		fmt.Printf("  YAML block does not parse as a whole: %s\n", r.BlockError)
	}
	fmt.Printf("  lenient rows %d, skipped rows %d, warnings %d, unresolved deps %d\n",
		len(r.Lenient), len(r.Skipped), len(r.Warnings), len(r.DepsUnresolved))
}

func sorted(m map[string]int) string {
	var ks []string
	for k := range m {
		ks = append(ks, k)
	}
	sort.Strings(ks)
	s := ""
	for _, k := range ks {
		s += fmt.Sprintf("%s:%d ", k, m[k])
	}
	return s
}

func write(path string, data []byte) {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		fail(err)
	}
	if err := os.WriteFile(path, data, 0o644); err != nil {
		fail(err)
	}
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, "import-backlog:", err)
	os.Exit(1)
}

package main

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

const service = `{"bomFormat":"CycloneDX","specVersion":"1.6",
 "metadata":{"component":{"bom-ref":"pkg:maven/edge@1","name":"edge"}},
 "components":[{"bom-ref":"pkg:maven/lib@1"}],
 "dependencies":[{"ref":"pkg:maven/edge@1","dependsOn":["pkg:maven/lib@1"]},{"ref":"pkg:maven/lib@1"}]}`

const edgeInit = `{"bomFormat":"CycloneDX","specVersion":"1.6",
 "metadata":{"component":{"bom-ref":"pkg:golang/edge-init","name":"edge-init"}},
 "components":[{"bom-ref":"pkg:golang/golang.org/x/sys@v0.32.0"}],
 "dependencies":[{"ref":"pkg:golang/edge-init","dependsOn":["pkg:golang/golang.org/x/sys@v0.32.0"]},
  {"ref":"pkg:golang/golang.org/x/sys@v0.32.0"}]}`

const wireguard = `{"bomFormat":"CycloneDX","specVersion":"1.6",
 "metadata":{"component":{"bom-ref":"pkg:golang/wireguard","name":"wireguard"}},
 "components":[{"bom-ref":"pkg:golang/golang.org/x/sys@v0.32.0"}],
 "dependencies":[{"ref":"pkg:golang/wireguard","dependsOn":["pkg:golang/golang.org/x/sys@v0.32.0"]},
  {"ref":"pkg:golang/golang.org/x/sys@v0.32.0"}]}`

func write(t *testing.T, dir, name, body string) string {
	t.Helper()
	path := filepath.Join(dir, name)
	if err := os.WriteFile(path, []byte(body), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestMergeAddsGoBinaries(t *testing.T) {
	dir := t.TempDir()
	var out bytes.Buffer
	err := run([]string{
		write(t, dir, "s.json", service),
		write(t, dir, "e.json", edgeInit),
		write(t, dir, "w.json", wireguard),
	}, &out)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	if err := json.Unmarshal(out.Bytes(), &doc); err != nil {
		t.Fatal(err)
	}
	if got := field2Ref(doc); got != "pkg:maven/edge@1" {
		t.Fatalf("the service stays the main component, got %q", got)
	}
	var components []string
	for _, c := range list(doc, "components") {
		components = append(components, field(c, "bom-ref"))
	}
	want := []string{"pkg:maven/lib@1", "pkg:golang/edge-init",
		"pkg:golang/golang.org/x/sys@v0.32.0", "pkg:golang/wireguard"}
	if !reflect.DeepEqual(components, want) {
		t.Fatalf("components: got %v, want %v", components, want)
	}
	deps := list(doc, "dependencies")
	if len(deps) != 5 {
		t.Fatalf("want 5 dependency entries, got %d", len(deps))
	}
	root := deps[0].(map[string]any)["dependsOn"]
	wantRoot := []any{"pkg:maven/lib@1", "pkg:golang/edge-init", "pkg:golang/wireguard"}
	if !reflect.DeepEqual(root, wantRoot) {
		t.Fatalf("the service's entry: got %v, want %v", root, wantRoot)
	}
}

func TestMergeRefusesBadInput(t *testing.T) {
	dir := t.TempDir()
	s := write(t, dir, "s.json", service)
	cases := map[string][]string{
		"one file":          {s},
		"not cyclonedx":     {s, write(t, dir, "x.json", `{"bomFormat":"SPDX"}`)},
		"no main component": {s, write(t, dir, "m.json", `{"bomFormat":"CycloneDX"}`)},
		"missing file":      {s, filepath.Join(dir, "absent.json")},
	}
	for name, args := range cases {
		if err := run(args, &bytes.Buffer{}); err == nil {
			t.Errorf("%s: want an error", name)
		}
	}
}

func field2Ref(doc map[string]any) string {
	c, _ := field2(doc, "metadata", "component")
	return field(c, "bom-ref")
}

// sbom-merge adds the image's Go binaries to the service's CycloneDX document.
//
// The image ships the native edge (described by cyclonedx-maven) and two Go binaries, qits-edge-init
// and wireguard-go (described by cyclonedx-gomod). The release submits ONE SBOM per image, so this
// tool writes one document: the first file, with every later file's main component, components and
// dependencies added. Entries already present (same bom-ref) are kept as they are. The main
// components of the later files are also listed under the first file's own dependency entry, so
// the document says the image ships them.
//
// Usage: sbom-merge <service.json> <go.json>... > sbom.json
package main

import (
	"encoding/json"
	"fmt"
	"io"
	"os"
)

func main() {
	if err := run(os.Args[1:], os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, "sbom-merge:", err)
		os.Exit(1)
	}
}

func run(args []string, out io.Writer) error {
	if len(args) < 2 {
		return fmt.Errorf("usage: sbom-merge <service.json> <go.json>...")
	}
	docs := make([]map[string]any, 0, len(args))
	for _, path := range args {
		doc, err := read(path)
		if err != nil {
			return err
		}
		docs = append(docs, doc)
	}
	merged, err := merge(docs[0], docs[1:])
	if err != nil {
		return err
	}
	enc := json.NewEncoder(out)
	enc.SetIndent("", "  ")
	return enc.Encode(merged)
}

func read(path string) (map[string]any, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var doc map[string]any
	if err := json.Unmarshal(data, &doc); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	if doc["bomFormat"] != "CycloneDX" {
		return nil, fmt.Errorf("%s: not a CycloneDX document", path)
	}
	return doc, nil
}

// merge adds every extra document to base and returns base.
func merge(base map[string]any, extras []map[string]any) (map[string]any, error) {
	components := list(base, "components")
	dependencies := list(base, "dependencies")
	haveComponent := refs(components, "bom-ref")
	haveDependency := refs(dependencies, "ref")
	var shipped []any

	addComponent := func(c any) {
		ref := field(c, "bom-ref")
		if ref == "" || haveComponent[ref] {
			return
		}
		haveComponent[ref] = true
		components = append(components, c)
	}
	for _, extra := range extras {
		main, _ := field2(extra, "metadata", "component")
		if main == nil || field(main, "bom-ref") == "" {
			return nil, fmt.Errorf("a Go document has no metadata.component with a bom-ref")
		}
		addComponent(main)
		shipped = append(shipped, field(main, "bom-ref"))
		for _, c := range list(extra, "components") {
			addComponent(c)
		}
		for _, d := range list(extra, "dependencies") {
			ref := field(d, "ref")
			if ref == "" || haveDependency[ref] {
				continue
			}
			haveDependency[ref] = true
			dependencies = append(dependencies, d)
		}
	}

	// The base document's own entry depends on what the image also ships.
	root, _ := field2(base, "metadata", "component")
	rootRef := field(root, "bom-ref")
	if rootRef != "" {
		found := false
		for _, d := range dependencies {
			if field(d, "ref") != rootRef {
				continue
			}
			found = true
			entry := d.(map[string]any)
			on, _ := entry["dependsOn"].([]any)
			entry["dependsOn"] = append(on, shipped...)
		}
		if !found {
			dependencies = append(dependencies, map[string]any{"ref": rootRef, "dependsOn": shipped})
		}
	}

	base["components"] = components
	base["dependencies"] = dependencies
	return base, nil
}

func list(doc map[string]any, key string) []any {
	l, _ := doc[key].([]any)
	return l
}

func refs(entries []any, key string) map[string]bool {
	seen := map[string]bool{}
	for _, e := range entries {
		if r := field(e, key); r != "" {
			seen[r] = true
		}
	}
	return seen
}

func field(v any, key string) string {
	m, _ := v.(map[string]any)
	s, _ := m[key].(string)
	return s
}

func field2(v map[string]any, outer, inner string) (any, bool) {
	m, ok := v[outer].(map[string]any)
	if !ok {
		return nil, false
	}
	c, ok := m[inner]
	return c, ok
}

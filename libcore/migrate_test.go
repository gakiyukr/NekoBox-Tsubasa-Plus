package libcore

import (
	"os"
	"testing"
)

// TestMigrateFromStdin migrates a config file given in
// TEST_MIGRATE_INPUT and writes the result to TEST_MIGRATE_OUTPUT.
// Used by the local audit loop; skipped in normal `go test ./...`.
func TestMigrateFromStdin(t *testing.T) {
	in := os.Getenv("TEST_MIGRATE_INPUT")
	out := os.Getenv("TEST_MIGRATE_OUTPUT")
	if in == "" || out == "" {
		t.Skip("audit-only test; set TEST_MIGRATE_INPUT/TEST_MIGRATE_OUTPUT")
	}
	raw, err := os.ReadFile(in)
	if err != nil {
		t.Fatal(err)
	}
	migrated := migrateOutboundDomainStrategy(migrateLegacyInboundFields(migrateLegacyDNS(raw)))
	if err := os.WriteFile(out, migrated, 0o644); err != nil {
		t.Fatal(err)
	}
}

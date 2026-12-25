package libcore

import (
	"encoding/json"
	"net"
	"net/url"
	"strconv"
	"strings"
)

// migrateLegacyDNS rewrites the sing-box 1.12-style DNS config that the app's
// ConfigBuilder still generates into the formats required by sing-box 1.14:
//   - the global dns.fakeip object is removed and becomes a fakeip server
//   - address-based servers become typed servers (local/udp/tls/https/quic/h3)
//   - the rcode://success dns-block server is removed; rules referencing it
//     become action: reject
//   - route.default_domain_resolver is set so server hostnames (DoH/DoT)
//     resolve through the local system resolver
//
// The rewrite is a no-op for configs that already use the new format.
func migrateLegacyDNS(raw []byte) []byte {
	var root map[string]any
	if err := json.Unmarshal(raw, &root); err != nil {
		return raw
	}
	dnsObj, ok := root["dns"].(map[string]any)
	if !ok {
		return raw
	}
	changed := false

	var fake4, fake6 string
	if fp, hasFake := dnsObj["fakeip"].(map[string]any); hasFake {
		if enabled, _ := fp["enabled"].(bool); enabled {
			fake4, _ = fp["inet4_range"].(string)
			fake6, _ = fp["inet6_range"].(string)
		}
		delete(dnsObj, "fakeip")
		changed = true
	}

	servers, _ := dnsObj["servers"].([]any)
	migrated := make([]any, 0, len(servers)+1)
	hasFakeServer := false
	for _, item := range servers {
		server, isMap := item.(map[string]any)
		if !isMap {
			migrated = append(migrated, item)
			continue
		}
		if serverType, hasType := server["type"].(string); hasType {
			if serverType == "fakeip" {
				hasFakeServer = true
			}
			migrated = append(migrated, server)
			continue
		}
		address, _ := server["address"].(string)
		if address == "" {
			migrated = append(migrated, item)
			continue
		}
		tag, _ := server["tag"].(string)
		if tag == "dns-block" {
			// Rewritten to a reject rule below; the server itself has no 1.14 type.
			changed = true
			continue
		}
		next := map[string]any{"tag": tag}
		if detour, hasDetour := server["detour"]; hasDetour {
			next["detour"] = detour
		}
		switch {
		case address == "local":
			next["type"] = "local"
		case address == "fakeip":
			next["type"] = "fakeip"
			hasFakeServer = true
			if fake4 != "" {
				next["inet4_range"] = fake4
			}
			if fake6 != "" {
				next["inet6_range"] = fake6
			}
		case strings.HasPrefix(address, "https://"):
			if parsed, err := url.Parse(address); err == nil {
				next["type"] = "https"
				next["server"] = parsed.Hostname()
				applyPort(next, parsed.Port())
				if parsed.Path != "" {
					next["path"] = parsed.Path
				}
			} else {
				migrated = append(migrated, item)
				continue
			}
		case strings.HasPrefix(address, "tls://"):
			if parsed, err := url.Parse(address); err == nil {
				next["type"] = "tls"
				next["server"] = parsed.Hostname()
				applyPort(next, parsed.Port())
			} else {
				migrated = append(migrated, item)
				continue
			}
		case strings.HasPrefix(address, "quic://"), strings.HasPrefix(address, "h3://"):
			if parsed, err := url.Parse(address); err == nil {
				if strings.HasPrefix(address, "h3://") {
					next["type"] = "h3"
					if parsed.Path != "" {
						next["path"] = parsed.Path
					}
				} else {
					next["type"] = "quic"
				}
				next["server"] = parsed.Hostname()
				applyPort(next, parsed.Port())
			} else {
				migrated = append(migrated, item)
				continue
			}
		case strings.HasPrefix(address, "udp://"):
			if parsed, err := url.Parse(address); err == nil {
				next["type"] = "udp"
				next["server"] = parsed.Hostname()
				applyPort(next, parsed.Port())
			} else {
				migrated = append(migrated, item)
				continue
			}
		case strings.HasPrefix(address, "rcode://"):
			// No 1.14 equivalent server type; an empty hosts server answers nothing.
			next["type"] = "hosts"
			next["predefined"] = map[string]any{}
		default:
			host, port := splitHostPort(address)
			next["type"] = "udp"
			next["server"] = host
			if port > 0 {
				next["server_port"] = port
			}
		}
		migrated = append(migrated, next)
		changed = true
	}
	if !hasFakeServer && fake4 != "" {
		fakeServer := map[string]any{"type": "fakeip", "tag": "dns-fake", "inet4_range": fake4}
		if fake6 != "" {
			fakeServer["inet6_range"] = fake6
		}
		migrated = append(migrated, fakeServer)
	}
	dnsObj["servers"] = migrated

	if rules, hasRules := dnsObj["rules"].([]any); hasRules {
		for _, item := range rules {
			rule, isMap := item.(map[string]any)
			if !isMap {
				continue
			}
			if server, _ := rule["server"].(string); server == "dns-block" {
				delete(rule, "server")
				delete(rule, "disable_cache")
				rule["action"] = "reject"
				changed = true
			}
		}
	}

	route, hasRoute := root["route"].(map[string]any)
	if !hasRoute {
		route = map[string]any{}
		root["route"] = route
	}
	if _, hasResolver := route["default_domain_resolver"]; !hasResolver {
		route["default_domain_resolver"] = map[string]any{
			"server":   "dns-local",
			"strategy": "prefer_ipv4",
		}
		changed = true
	}

	if !changed {
		return raw
	}
	out, err := json.Marshal(root)
	if err != nil {
		return raw
	}
	return out
}

func applyPort(server map[string]any, port string) {
	if port == "" {
		return
	}
	if parsed, err := strconv.Atoi(port); err == nil {
		server["server_port"] = parsed
	}
}

func splitHostPort(address string) (string, int) {
	if host, port, err := net.SplitHostPort(address); err == nil {
		parsed, _ := strconv.Atoi(port)
		return host, parsed
	}
	return strings.Trim(address, "[]"), 0
}

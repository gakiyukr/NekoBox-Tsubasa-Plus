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
//   - address_resolver/address_strategy/strategy move into domain_resolver
//   - the rcode://success dns-block server is removed; rules referencing it
//     become action: reject
//   - route.default_domain_resolver is set so server hostnames (DoH/DoT)
//     resolve through the local system resolver
//   - the tun inbound's legacy inet4_address/inet6_address fields are merged
//     into the address list
//
// The rewrite is a no-op for configs that already use the new format.
func migrateLegacyDNS(raw []byte) []byte {
	var root map[string]any
	if err := json.Unmarshal(raw, &root); err != nil {
		return raw
	}
	migrateTunAddresses(root)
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
		// Legacy resolver fields: address_resolver names the server that
		// resolves this server's own hostname; address_strategy/strategy carry
		// the resolution strategy. In 1.14 both live in domain_resolver.
		if resolver, hasResolver := server["address_resolver"].(string); hasResolver && resolver != "" {
			if strategy, hasStrategy := server["address_strategy"].(string); hasStrategy && strategy != "" {
				next["domain_resolver"] = map[string]any{"server": resolver, "strategy": strategy}
			} else {
				next["domain_resolver"] = resolver
			}
		} else if strategy, hasStrategy := server["address_strategy"].(string); hasStrategy && strategy != "" {
			// strategy without a resolver: default to the local server
			next["domain_resolver"] = map[string]any{"server": "dns-local", "strategy": strategy}
		}
		if strategy, hasStrategy := server["strategy"].(string); hasStrategy && strategy != "" {
			// The per-server query strategy moved to the global DNS client
			// options in 1.14; keep the first one seen.
			if _, has := dnsObj["strategy"]; !has {
				dnsObj["strategy"] = strategy
			}
			changed = true
		}
		delete(server, "address_resolver")
		delete(server, "address_strategy")
		delete(server, "strategy")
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

	// The DNS rule item `outbound: "any"` (loop protection for outbound
	// hostname resolution) was removed in 1.14; its replacement is
	// route.default_domain_resolver. Remember which server it pointed at.
	resolverServer := ""
	if rules, hasRules := dnsObj["rules"].([]any); hasRules {
		kept := make([]any, 0, len(rules))
		for _, item := range rules {
			rule, isMap := item.(map[string]any)
			if !isMap {
				kept = append(kept, item)
				continue
			}
			if server, _ := rule["server"].(string); server == "dns-block" {
				delete(rule, "server")
				delete(rule, "disable_cache")
				rule["action"] = "reject"
				changed = true
			}
			if rawOutbound, hasOutbound := rule["outbound"]; hasOutbound {
				var outboundValues []any
				switch v := rawOutbound.(type) {
				case string:
					outboundValues = []any{v}
				case []any:
					outboundValues = v
				}
				if len(outboundValues) == 1 && outboundValues[0] == "any" {
					if resolverServer == "" {
						resolverServer, _ = rule["server"].(string)
					}
					changed = true
					continue // drop the rule; default_domain_resolver covers it
				}
				// A rule matching a named outbound: the match field is gone.
				// Drop the condition and keep the domain/server part.
				delete(rule, "outbound")
				changed = true
			}
			kept = append(kept, rule)
		}
		dnsObj["rules"] = kept
	}

	route, hasRoute := root["route"].(map[string]any)
	if !hasRoute {
		route = map[string]any{}
		root["route"] = route
	}
	if _, hasResolver := route["default_domain_resolver"]; !hasResolver {
		if resolverServer == "" {
			resolverServer = "dns-local"
		}
		route["default_domain_resolver"] = map[string]any{
			"server":   resolverServer,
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

// migrateTunAddresses merges the tun inbound's legacy inet4_address and
// inet6_address lists into the single address field required since 1.12.
func migrateTunAddresses(root map[string]any) {
	inbounds, ok := root["inbounds"].([]any)
	if !ok {
		return
	}
	for _, item := range inbounds {
		inbound, isMap := item.(map[string]any)
		if !isMap {
			continue
		}
		if t, _ := inbound["type"].(string); t != "tun" {
			continue
		}
		v4, _ := inbound["inet4_address"].([]any)
		v6, _ := inbound["inet6_address"].([]any)
		if len(v4) == 0 && len(v6) == 0 {
			continue
		}
		addresses := append(append([]any{}, v4...), v6...)
		inbound["address"] = addresses
		delete(inbound, "inet4_address")
		delete(inbound, "inet6_address")
	}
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

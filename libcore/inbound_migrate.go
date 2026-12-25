package libcore

import (
	"encoding/json"
)

// migrateLegacyInboundFields rewrites the inbound fields removed in sing-box
// 1.13 (sniff, sniff_override_destination, sniff_timeout, domain_strategy,
// udp_disable_domain_unmapping) into the equivalent route rule actions:
// a sniff action rule for the inbounds that enabled sniffing, and a resolve
// action rule carrying the target-resolution strategy. The legacy fields are
// deleted so the config decodes on sing-box 1.14.
func migrateLegacyInboundFields(raw []byte) []byte {
	var root map[string]any
	if err := json.Unmarshal(raw, &root); err != nil {
		return raw
	}
	inbounds, ok := root["inbounds"].([]any)
	if !ok {
		return raw
	}
	changed := false
	needSniff := false
	var sniffTimeout string
	var resolveStrategy string
	for _, item := range inbounds {
		inbound, isMap := item.(map[string]any)
		if !isMap {
			continue
		}
		if enabled, hasSniff := inbound["sniff"].(bool); hasSniff && enabled {
			needSniff = true
		}
		if timeout, hasTimeout := inbound["sniff_timeout"].(string); hasTimeout && timeout != "" {
			sniffTimeout = timeout
		}
		if strategy, hasStrategy := inbound["domain_strategy"].(string); hasStrategy && strategy != "" && strategy != "as_is" {
			resolveStrategy = strategy
		}
		for _, key := range []string{
			"sniff",
			"sniff_override_destination",
			"sniff_timeout",
			"domain_strategy",
			"udp_disable_domain_unmapping",
		} {
			if _, has := inbound[key]; has {
				delete(inbound, key)
				changed = true
			}
		}
	}
	if !changed {
		return raw
	}

	route, hasRoute := root["route"].(map[string]any)
	if !hasRoute {
		route = map[string]any{}
		root["route"] = route
	}
	rules, _ := route["rules"].([]any)
	prefix := make([]any, 0, 2)
	if needSniff {
		sniffRule := map[string]any{"action": "sniff"}
		if sniffTimeout != "" {
			sniffRule["timeout"] = sniffTimeout
		}
		prefix = append(prefix, sniffRule)
	}
	if resolveStrategy != "" {
		prefix = append(prefix, map[string]any{
			"action":   "resolve",
			"strategy": resolveStrategy,
		})
	}
	if len(prefix) > 0 {
		route["rules"] = append(prefix, rules...)
	}

	out, err := json.Marshal(root)
	if err != nil {
		return raw
	}
	return out
}

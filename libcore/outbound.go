package libcore

import "encoding/json"

// migrateOutboundDomainStrategy rewrites the outbound-level legacy
// domain_strategy option (removed in 1.14 behind an env opt-in) into
// domain_resolver: {server: dns-direct, strategy}. The app already forces
// server hostnames through the direct DNS server, so dns-direct matches the
// old behaviour.
func migrateOutboundDomainStrategy(raw []byte) []byte {
	var root map[string]any
	if err := json.Unmarshal(raw, &root); err != nil {
		return raw
	}
	outbounds, ok := root["outbounds"].([]any)
	if !ok {
		return raw
	}
	changed := false
	for _, item := range outbounds {
		outbound, isMap := item.(map[string]any)
		if !isMap {
			continue
		}
		strategy, hasStrategy := outbound["domain_strategy"].(string)
		if !hasStrategy || strategy == "" {
			continue
		}
		delete(outbound, "domain_strategy")
		if _, has := outbound["domain_resolver"]; !has {
			outbound["domain_resolver"] = map[string]any{
				"server":   "dns-direct",
				"strategy": strategy,
			}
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

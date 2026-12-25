package libcore

import "encoding/json"

// migrateDirectOutbounds removes the empty direct outbounds that NekoBox
// emits for detour targets. sing-box 1.14 rejects a DNS transport whose
// detour points to a direct outbound with no dialer options
// ("detour to an empty direct outbound makes no sense"); detour is
// optional, so pointing at nothing dials directly with the default
// network settings.
func migrateDirectOutbounds(raw []byte) []byte {
	var root map[string]any
	if err := json.Unmarshal(raw, &root); err != nil {
		return raw
	}
	outbounds, ok := root["outbounds"].([]any)
	if !ok {
		return raw
	}
	emptyTags := map[string]bool{}
	for _, item := range outbounds {
		outbound, isMap := item.(map[string]any)
		if !isMap {
			continue
		}
		if t, _ := outbound["type"].(string); t != "direct" {
			continue
		}
		// A direct outbound with no detour/dialer fields other than tag/type is "empty".
		extra := 0
		for k := range outbound {
			switch k {
			case "type", "tag", "domain_strategy":
			default:
				extra++
			}
		}
		if extra == 0 {
			if tag, _ := outbound["tag"].(string); tag != "" {
				emptyTags[tag] = true
			}
		}
	}
	if len(emptyTags) == 0 {
		return raw
	}
	changed := false
	dnsObj, _ := root["dns"].(map[string]any)
	if dnsObj != nil {
		if servers, ok := dnsObj["servers"].([]any); ok {
			for _, item := range servers {
				server, isMap := item.(map[string]any)
				if !isMap {
					continue
				}
				if detour, _ := server["detour"].(string); emptyTags[detour] {
					delete(server, "detour")
					changed = true
				}
			}
		}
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

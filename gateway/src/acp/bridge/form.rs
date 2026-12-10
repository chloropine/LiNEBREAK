use super::INVALID;
use crate::store::{Api, BAD};
use serde_json::{Value, json};

fn keys(value: &Value, permitted: &[&str]) -> Api<()> {
    value
        .as_object()
        .filter(|o| o.keys().all(|k| permitted.contains(&k.as_str())))
        .map(|_| ())
        .ok_or(BAD)
}
fn options(v: &Value) -> Api<Vec<Value>> {
    if let Some(values) = v["enum"].as_array() {
        let labels = v
            .get("enumNames")
            .map(|l| l.as_array().filter(|a| a.len() == values.len()).ok_or(BAD))
            .transpose()?;
        return values
            .iter()
            .enumerate()
            .map(|(i, x)| {
                let value = x.as_str().ok_or(BAD)?;
                let label = labels
                    .map(|l| l[i].as_str().ok_or(BAD))
                    .transpose()?
                    .unwrap_or(value);
                Ok(json!({"value":value,"label":label}))
            })
            .collect();
    }
    let choices = v["oneOf"].as_array().or(v["anyOf"].as_array()).ok_or(BAD)?;
    choices
        .iter()
        .map(|x| {
            keys(x, &["const", "title", "description"])?;
            let value = x["const"].as_str().ok_or(BAD)?;
            let mut option = json!({"value":value,"label":x["title"].as_str().unwrap_or(value)});
            if let Some(description) = x["description"].as_str() {
                option["description"] = json!(description);
            }
            Ok(option)
        })
        .collect()
}
pub fn fields(p: &Value, harness: &str) -> Api<Vec<Value>> {
    let mut fields = schema_fields(p, harness)?;
    for (index, custom) in custom_fields(&fields).into_iter().rev() {
        if let Some(field) = fields.iter_mut().find(|f| f["key"] == custom) {
            field["custom"] = json!(true);
        }
        fields.remove(index);
    }
    Ok(fields)
}

fn is_choice_field(q: &Value) -> bool {
    matches!(q["type"].as_str(), Some("string" | "multiselect"))
        && q["required"] == false
        && q["options"].as_array().is_some_and(|o| !o.is_empty())
}

fn is_other_title(title: &str) -> bool {
    matches!(
        title.trim().to_ascii_lowercase().as_str(),
        "other" | "custom" | "other (optional)" | "custom (optional)"
    )
}

// ACP adapters commonly pair a choice field with a separate optional free-text
// "Other" / "_custom" field (for example OpenCode's `qN` + `qN_custom`, or
// AntiGravity's choice field followed by an optional "Other" field). Fold each
// pair into a single choice field with `custom: true` and route custom answers
// back to the companion key on validation.
fn custom_fields(fields: &[Value]) -> Vec<(usize, String)> {
    let mut claimed = std::collections::HashSet::<String>::new();
    let mut pairs = Vec::new();
    for (index, f) in fields.iter().enumerate() {
        if f["type"] != "string" || f.get("options").is_some() || f["required"] == true {
            continue;
        }
        let Some(key) = f["key"].as_str() else {
            continue;
        };

        // 1. Key-suffix pair: `<base>_custom`, `<base>_other`, `<base>_text`,
        //    `<base>Custom`, or `<base>Other`.
        let suffix_match = ["_custom", "_other", "_text", "Custom", "Other"]
            .into_iter()
            .filter_map(|suffix| key.strip_suffix(suffix))
            .filter(|base| !base.is_empty())
            .find_map(|base| {
                fields
                    .iter()
                    .find(|q| q["key"] == base && is_choice_field(q) && !claimed.contains(base))
                    .map(|_| base.to_owned())
            });
        if let Some(base) = suffix_match {
            claimed.insert(base.clone());
            pairs.push((index, base));
            continue;
        }

        // 2. Adjacent "Other" / "Custom" field paired with the preceding choice field.
        if index > 0 {
            let prev = &fields[index - 1];
            let Some(base) = prev["key"].as_str() else {
                continue;
            };
            if !is_choice_field(prev) || claimed.contains(base) {
                continue;
            }
            let title_is_other = f["title"].as_str().is_some_and(is_other_title);
            let desc = f["description"].as_str().unwrap_or("").trim();
            let desc_lower = desc.to_ascii_lowercase();
            let desc_matches_freeform =
                desc_lower.starts_with("optional free-form") || desc_lower.starts_with("free-form");
            let desc_references_prev = ["title", "description"].into_iter().any(|k| {
                prev[k]
                    .as_str()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .is_some_and(|s| desc_lower.contains(&s.to_ascii_lowercase()))
            });
            if title_is_other && (desc.is_empty() || desc_matches_freeform || desc_references_prev)
            {
                claimed.insert(base.to_owned());
                pairs.push((index, base.to_owned()));
            }
        }
    }
    pairs
}

fn schema_fields(p: &Value, harness: &str) -> Api<Vec<Value>> {
    if p["mode"] == "url" {
        let raw = p["url"].as_str().ok_or(BAD)?;
        let url = url::Url::parse(raw).map_err(|_| BAD)?;
        if url.scheme() != "https"
            || url.host_str().is_none()
            || !url.username().is_empty()
            || url.password().is_some()
        {
            return Err(BAD);
        }
        return Ok(vec![
            json!({"key":"consent","type":"external","required":true,"title":format!("Open {} for {harness}",url.host_str().unwrap()),"url":raw}),
        ]);
    }
    if p["mode"] != "form" {
        return Err(BAD);
    }
    let s = &p["requestedSchema"];
    keys(
        s,
        &[
            "$schema",
            "type",
            "properties",
            "required",
            "additionalProperties",
            "title",
            "description",
        ],
    )?;
    if s["type"] != "object" || s.get("additionalProperties").is_some_and(|x| x != false) {
        return Err(BAD);
    }
    let props = s["properties"].as_object().ok_or(BAD)?;
    let required = match s.get("required") {
        None => &[][..],
        Some(v) => v.as_array().ok_or(BAD)?.as_slice(),
    };
    if !required
        .iter()
        .all(|k| k.as_str().is_some_and(|k| props.contains_key(k)))
    {
        return Err(BAD);
    }
    let mut fields = vec![];
    for (key, s) in props {
        let kind = s["type"].as_str().ok_or(BAD)?;
        let extra: &[&str] = match kind {
            "string" => &[
                "enum",
                "oneOf",
                "anyOf",
                "enumNames",
                "format",
                "minLength",
                "maxLength",
                "pattern",
            ],
            "number" | "integer" => &["minimum", "maximum"],
            "boolean" => &[],
            "array" => &["items", "minItems", "maxItems", "uniqueItems"],
            _ => return Err(BAD),
        };
        let mut allowed = vec!["type", "title", "description", "default"];
        allowed.extend(extra);
        keys(s, &allowed)?;
        let mut f = json!({"key":key,"type":if kind=="array"{"multiselect"}else{kind},"required":required.iter().any(|k|k==key)});
        for k in [
            "title",
            "description",
            "default",
            "minimum",
            "maximum",
            "minLength",
            "maxLength",
            "pattern",
            "format",
            "minItems",
            "maxItems",
        ] {
            if let Some(v) = s.get(k) {
                f[k] = v.clone();
            }
        }
        for k in ["title", "description", "pattern", "format"] {
            if f.get(k).is_some_and(|v| !v.is_string()) {
                return Err(BAD);
            }
        }
        for k in ["minimum", "maximum"] {
            if f.get(k).is_some_and(|v| !v.is_number()) {
                return Err(BAD);
            }
        }
        for k in ["minItems", "maxItems", "minLength", "maxLength"] {
            if f.get(k).is_some_and(|v| !v.is_u64()) {
                return Err(BAD);
            }
        }
        if let Some(pattern) = f["pattern"].as_str() {
            regex::Regex::new(pattern).map_err(|_| BAD)?;
        }
        if f["format"]
            .as_str()
            .is_some_and(|k| !matches!(k, "email" | "uri" | "date" | "date-time"))
        {
            return Err(BAD);
        }
        if kind == "array" {
            let item = &s["items"];
            keys(item, &["type", "enum", "enumNames", "anyOf", "oneOf"])?;
            if item.get("type").is_some_and(|t| t != "string")
                || s.get("uniqueItems").is_some_and(|x| !x.is_boolean())
            {
                return Err(BAD);
            }
            f["options"] = json!(options(item)?);
        } else if ["enum", "oneOf", "anyOf"]
            .iter()
            .any(|key| s.get(*key).is_some())
        {
            f["options"] = json!(options(s)?);
        }
        fields.push(f);
    }
    Ok(fields)
}

pub fn validate(p: &Value, answer: &Value) -> Api<Value> {
    let mut obj = answer.as_object().ok_or(INVALID)?.clone();
    let fields = schema_fields(p, "")?;
    for (index, base) in custom_fields(&fields) {
        let alternative = fields[index]["key"].as_str().unwrap();
        let offered = fields.iter().find(|f| f["key"] == base).unwrap();
        let known = |text: &str| {
            offered["options"]
                .as_array()
                .unwrap()
                .iter()
                .any(|v| v["value"] == text)
        };
        // The REST answer uses the visible field key for both named and custom options.
        if offered["type"] == "string"
            && let Some(text) = obj.get(&base).and_then(Value::as_str)
            && !known(text)
        {
            if obj.contains_key(alternative) {
                return Err(INVALID);
            }
            let text = obj.remove(&base).unwrap();
            obj.insert(alternative.into(), text);
        } else if offered["type"] == "multiselect"
            && let Some(arr) = obj.get(&base).and_then(Value::as_array).cloned()
            && arr.iter().all(|v| v.is_string())
        {
            let (selected, custom): (Vec<Value>, Vec<String>) =
                arr.into_iter().fold((vec![], vec![]), |(mut s, mut c), v| {
                    let text = v.as_str().unwrap();
                    if known(text) {
                        s.push(v);
                    } else if !text.trim().is_empty() {
                        c.push(text.to_owned());
                    }
                    (s, c)
                });
            if !custom.is_empty() {
                if obj.contains_key(alternative) {
                    return Err(INVALID);
                }
                if selected.is_empty() {
                    obj.remove(&base);
                } else {
                    obj.insert(base.clone(), Value::Array(selected));
                }
                obj.insert(alternative.into(), json!(custom.join(", ")));
            }
        }
    }
    if obj
        .keys()
        .any(|k| !fields.iter().any(|f| f["key"] == k.as_str()))
    {
        return Err(INVALID);
    }
    for f in fields {
        let key = f["key"].as_str().unwrap();
        let Some(v) = obj.get(key) else {
            if f["required"] == true {
                return Err(INVALID);
            }
            continue;
        };
        let allowed = |s: &str| {
            f["options"]
                .as_array()
                .is_none_or(|a| a.iter().any(|opt| opt["value"] == s))
        };
        let bounds = |n: usize, min: &str, max: &str| {
            f[min].as_u64().is_none_or(|m| n as u64 >= m)
                && f[max].as_u64().is_none_or(|m| n as u64 <= m)
        };
        let valid = match f["type"].as_str() {
            Some("external") => v == true,
            Some("boolean") => v.is_boolean(),
            Some("number" | "integer") => v.as_f64().is_some_and(|n| {
                (f["type"] != "integer" || n.fract() == 0.)
                    && f["minimum"].as_f64().is_none_or(|m| n >= m)
                    && f["maximum"].as_f64().is_none_or(|m| n <= m)
            }),
            Some("string") => v.as_str().is_some_and(|s| {
                allowed(s)
                    && bounds(s.chars().count(), "minLength", "maxLength")
                    && f["pattern"]
                        .as_str()
                        .is_none_or(|p| regex::Regex::new(p).is_ok_and(|r| r.is_match(s)))
                    && match f["format"].as_str() {
                        Some("uri") => url::Url::parse(s).is_ok(),
                        Some("email") => s.split_once('@').is_some_and(|(l, r)| {
                            !l.is_empty()
                                && !r.is_empty()
                                && !r.contains('@')
                                && !s.chars().any(char::is_whitespace)
                        }),
                        Some("date") => chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d").is_ok(),
                        Some("date-time") => chrono::DateTime::parse_from_rfc3339(s).is_ok(),
                        _ => true,
                    }
            }),
            Some("multiselect") => v.as_array().is_some_and(|a| {
                bounds(a.len(), "minItems", "maxItems")
                    && a.iter().all(|s| s.as_str().is_some_and(allowed))
                    && (p["requestedSchema"]["properties"][key]["uniqueItems"] != true
                        || a.iter().enumerate().all(|(i, v)| !a[..i].contains(v)))
            }),
            _ => false,
        };
        if !valid {
            return Err(INVALID);
        }
    }
    Ok(if p["mode"] == "url" {
        json!({"action":"accept"})
    } else {
        json!({"action":"accept","content":obj})
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn folds_adjacent_other_freeform_fields_across_harnesses_and_round_trips() {
        let schema = json!({
            "mode": "form",
            "message": "Architecture",
            "requestedSchema": {
                "type": "object",
                "properties": {
                    "q0": {
                        "type": "string",
                        "title": "How should the new site's backend relate?",
                        "enum": ["separate", "shared_auth"]
                    },
                    "q0_freeform": {
                        "type": "string",
                        "title": "Other",
                        "description": "Optional free-form answer to: How should the new site's backend relate?"
                    },
                    "q1": {
                        "type": "array",
                        "title": "Regions",
                        "items": { "type": "string", "enum": ["us", "eu"] }
                    },
                    "q1_other": {
                        "type": "string",
                        "title": "Other",
                        "description": "Optional free-form answer to: Regions"
                    }
                }
            }
        });

        let projected = fields(&schema, "AntiGravity").unwrap();
        assert_eq!(projected.len(), 2);
        assert_eq!(projected[0]["key"], "q0");
        assert_eq!(projected[0]["custom"], true);
        assert_eq!(projected[1]["key"], "q1");
        assert_eq!(projected[1]["custom"], true);

        // Picking known option omits the companion Other key.
        let named = validate(&schema, &json!({"q0": "separate", "q1": ["us"]})).unwrap();
        assert_eq!(
            named,
            json!({"action": "accept", "content": {"q0": "separate", "q1": ["us"]}})
        );

        // Entering custom text routes to the companion key for both single-select and multiselect.
        let custom = validate(
            &schema,
            &json!({"q0": "Hybrid setup", "q1": ["us", "caribbean"]}),
        )
        .unwrap();
        assert_eq!(
            custom,
            json!({
                "action": "accept",
                "content": {
                    "q0_freeform": "Hybrid setup",
                    "q1": ["us"],
                    "q1_other": "caribbean"
                }
            })
        );
    }

    #[test]
    fn does_not_fold_unrelated_optional_text_or_required_choice_fields() {
        let schema = json!({
            "mode": "form",
            "message": "Deploy",
            "requestedSchema": {
                "type": "object",
                "required": ["env"],
                "properties": {
                    "env": {
                        "type": "string",
                        "title": "Environment",
                        "enum": ["staging", "prod"]
                    },
                    "env_other": {
                        "type": "string",
                        "title": "Other"
                    },
                    "notes": {
                        "type": "string",
                        "title": "Release notes"
                    }
                }
            }
        });

        let projected = fields(&schema, "Codex").unwrap();
        assert_eq!(projected.len(), 3);
        assert!(projected[0].get("custom").is_none());
    }
}

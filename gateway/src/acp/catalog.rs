use super::projection::Frames;
use crate::{config::Entry, store::*};
use rusqlite::{Connection, OptionalExtension, Transaction, params};
use serde_json::{Value, json};

pub fn choices(c: &Value, category: &str) -> Vec<(String, String)> {
    if let Some(opt) = option(c, category) {
        return option_choices(opt);
    }
    let (items, key) = if category == "mode" {
        (&c["modes"]["availableModes"], "id")
    } else {
        (&c["models"]["availableModels"], "modelId")
    };
    items
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|m| {
            let id = m[key].as_str()?;
            Some((id.into(), m["name"].as_str().unwrap_or(id).into()))
        })
        .collect()
}
fn option_choices(option: &Value) -> Vec<(String, String)> {
    fn walk(items: &Value, out: &mut Vec<(String, String)>) {
        for item in items.as_array().into_iter().flatten() {
            if let Some(id) = item["value"].as_str().filter(|id| !id.is_empty()) {
                if !out.iter().any(|(known, _)| known == id) {
                    out.push((id.into(), item["name"].as_str().unwrap_or(id).into()));
                }
            } else {
                walk(&item["options"], out);
            }
        }
    }
    let mut values = vec![];
    walk(&option["options"], &mut values);
    values
}

fn effort_alias(value: &Value) -> bool {
    let Some(value) = value.as_str() else {
        return false;
    };
    let normalized: String = value
        .chars()
        .filter(char::is_ascii_alphanumeric)
        .map(|c| c.to_ascii_lowercase())
        .collect();
    matches!(
        normalized.as_str(),
        "thoughtlevel"
            | "reasoningeffort"
            | "reasoninglevel"
            | "effort"
            | "thinking"
            | "thinkinglevel"
            | "intelligence"
            | "intelligencelevel"
            | "tier"
    )
}

pub fn effort_option(c: &Value) -> Option<&Value> {
    let options = c["configOptions"].as_array()?;
    options
        .iter()
        .find(|o| o["type"] == "select" && effort_alias(&o["category"]))
        .or_else(|| {
            options
                .iter()
                .find(|o| o["type"] == "select" && effort_alias(&o["id"]))
        })
}

pub fn supports_variant(option: &Value, value: &str) -> bool {
    option_choices(option).iter().any(|(id, _)| id == value)
}

pub(super) fn advertised_variants(c: &Value) -> Vec<String> {
    effort_option(c)
        .map(option_choices)
        .unwrap_or_default()
        .into_iter()
        .map(|(id, _)| id)
        .collect()
}

pub fn option<'a>(c: &'a Value, category: &str) -> Option<&'a Value> {
    c["configOptions"]
        .as_array()?
        .iter()
        .find(|o| o["type"] == "select" && (o["category"] == category || o["id"] == category))
}
pub(super) fn current<'a>(c: &'a Value, category: &str) -> Option<&'a str> {
    option(c, category)
        .and_then(|o| o["currentValue"].as_str())
        .or_else(|| {
            if category == "mode" {
                c["modes"]["currentModeId"].as_str()
            } else {
                c["models"]["currentModelId"].as_str()
            }
        })
}
pub fn model_ref(h: &str, id: &str) -> Value {
    // An unqualified ACP model belongs to the adapter catalog namespace.
    let provider = id.split_once('/').map(|(p, _)| p).unwrap_or(h);
    json!({"id":id,"providerID":provider})
}
pub fn usd(cost: &Value) -> Option<f64> {
    (cost["currency"] == "USD")
        .then(|| cost["amount"].as_f64())
        .flatten()
        .filter(|amount| *amount >= 0.0)
}
pub fn selected_model(c: &Value, h: &str) -> Option<Value> {
    let mut model = model_ref(h, current(c, "model")?);
    if let Some(option) = effort_option(c)
        && let Some(value) = option["currentValue"].as_str()
        && supports_variant(option, value)
    {
        model["variant"] = json!(value);
    }
    Some(model)
}
pub fn annotate(message: &mut Value, usage: &Value, c: &Value, harness: &str) {
    if let Some(model) = usage["modelId"]
        .as_str()
        .map(|id| model_ref(harness, id))
        .or_else(|| {
            message
                .get("model")
                .is_none()
                .then(|| selected_model(c, harness))
                .flatten()
        })
    {
        message["model"] = model;
    }
    let limit = usage["size"]
        .as_u64()
        .filter(|n| *n > 0)
        .or_else(|| context_limit(c, message["model"]["id"].as_str()?));
    let snapshot = usage["used"].as_u64();
    let expected = snapshot.or_else(|| token_total(&message["tokens"]));
    let breakdown = token_breakdown(usage).filter(|tokens| {
        token_total(tokens).is_some_and(|total| {
            expected.is_none_or(|used| total == used) && limit.is_none_or(|size| total <= size)
        })
    });
    if let Some(used) = snapshot {
        let used = limit.map_or(used, |size| used.min(size));
        message["tokens"] = breakdown.unwrap_or_else(|| tokens(used, 0, 0, 0, 0));
    } else if let Some(breakdown) = breakdown {
        message["tokens"] = breakdown;
    }
}

fn tokens(input: u64, output: u64, reasoning: u64, read: u64, write: u64) -> Value {
    json!({"input":input,"output":output,"reasoning":reasoning,"cache":{"read":read,"write":write}})
}

pub(super) fn token_total(value: &Value) -> Option<u64> {
    [
        value["input"].as_u64()?,
        value["output"].as_u64().unwrap_or_default(),
        value["reasoning"].as_u64().unwrap_or_default(),
        value["cache"]["read"].as_u64().unwrap_or_default(),
        value["cache"]["write"].as_u64().unwrap_or_default(),
    ]
    .into_iter()
    .try_fold(0u64, u64::checked_add)
}

fn token_breakdown(usage: &Value) -> Option<Value> {
    let v2 = &usage["tokens"];
    if let (Some(input), Some(output)) = (v2["input"].as_u64(), v2["output"].as_u64()) {
        return Some(tokens(
            input,
            output,
            v2["reasoning"].as_u64().unwrap_or_default(),
            v2["cache"]["read"].as_u64().unwrap_or_default(),
            v2["cache"]["write"].as_u64().unwrap_or_default(),
        ));
    }
    let details = usage.get("usage").unwrap_or(usage);
    let details = details.get("lastTokenUsage").unwrap_or(details);
    let mut input = details["inputTokens"].as_u64()?;
    let output = details["outputTokens"].as_u64()?;
    let mut reasoning = details["thoughtTokens"]
        .as_u64()
        .or(details["reasoningOutputTokens"].as_u64())
        .unwrap_or_default();
    let read = details["cachedReadTokens"]
        .as_u64()
        .or(details["cachedInputTokens"].as_u64())
        .unwrap_or_default();
    let write = details["cachedWriteTokens"].as_u64().unwrap_or_default();
    if let Some(total) = details["totalTokens"].as_u64() {
        // Some adapters count cached reads inside input and reasoning inside output.
        let sum = u128::from(input)
            + u128::from(output)
            + u128::from(reasoning)
            + u128::from(read)
            + u128::from(write);
        let overlap = sum.saturating_sub(u128::from(total));
        if overlap == u128::from(read) || overlap == u128::from(read) + u128::from(reasoning) {
            input = input.checked_sub(read)?;
        }
        let sum = u128::from(input)
            + u128::from(output)
            + u128::from(reasoning)
            + u128::from(read)
            + u128::from(write);
        if sum.saturating_sub(u128::from(total)) == u128::from(reasoning) && reasoning > 0 {
            reasoning = reasoning.min(output);
            return Some(tokens(input, output - reasoning, reasoning, read, write));
        }
        if sum != u128::from(total) {
            return None;
        }
    } else {
        // Without an inclusive/exclusive contract or a total, don't add the
        // optional buckets to the input/output again.
        return Some(tokens(input, output, 0, 0, 0));
    }
    Some(tokens(input, output, reasoning, read, write))
}
pub fn backfill_usage(tx: &Transaction, sid: &str, harness: &str) -> Api<()> {
    let c = for_session(tx, sid)?;
    let usage = &c["usage"];
    if !usage.is_object() {
        return Ok(());
    }
    let latest = tx.query_row(
        "SELECT id,body FROM messages WHERE session_id=? AND json_extract(body,'$.type')='assistant'
         ORDER BY seq DESC LIMIT 1", [sid], |r| Ok((r.get::<_,String>(0)?, r.get::<_,String>(1)?))
    ).optional()?;
    if let Some((id, raw)) = latest {
        let mut message: Value = serde_json::from_str(&raw)?;
        if message.get("tokens").is_none()
            || matches!((token_total(&message["tokens"]),usage["size"].as_u64()),(Some(tokens),Some(limit)) if limit>0 && tokens>limit)
        {
            annotate(&mut message, usage, &c, harness);
        } else if message.get("model").is_none()
            && let Some(model) = selected_model(&c, harness)
        {
            message["model"] = model;
        }
        let updated = message.to_string();
        if updated != raw {
            tx.execute(
                "UPDATE messages SET body=? WHERE session_id=? AND id=?",
                params![updated, sid, id],
            )?;
        }
    }
    Ok(())
}
pub fn record_turn_cost(tx: &Transaction, sid: &str, result: &Value) -> Api<()> {
    let Some(cost) = usd(result.get("cost").unwrap_or(&result["usage"]["cost"])) else {
        return Ok(());
    };
    let mut c = for_session(tx, sid)?;
    c["cost"] = json!(
        c["cost"]
            .as_f64()
            .or_else(|| usd(&c["usage"]["cost"]))
            .unwrap_or_default()
            + cost
    );
    tx.execute(
        "UPDATE sessions SET catalog=? WHERE id=?",
        params![c.to_string(), sid],
    )?;
    Ok(())
}
pub fn selected(session: &mut Value, c: &Value, h: &str) {
    if let Some(amount) = c["cost"].as_f64().or_else(|| usd(&c["usage"]["cost"])) {
        session["cost"] = json!(amount);
    }
    if let Some(id) = current(c, "mode") {
        session["agent"] = json!(id);
    }
    if let Some(model) = selected_model(c, h) {
        session["model"] = model;
    }
}
pub fn for_session(db: &Connection, sid: &str) -> Api<Value> {
    let s: String = db.query_row("SELECT catalog FROM sessions WHERE id=?", [sid], |r| {
        r.get(0)
    })?;
    Ok(serde_json::from_str(&s)?)
}
pub fn persist(tx: &Transaction, h: &str, directory: &str, c: &Value) -> Api<()> {
    for (category, kind, legacy) in [
        ("mode", "agent_inventory", "modes"),
        ("model", "model_inventory", "models"),
    ] {
        if choices(c, category).is_empty() {
            continue;
        }
        let mut inventory = json!({});
        if let Some(value) = c.get(legacy) {
            inventory[legacy] = value.clone();
        }
        if let Some(value) = option(c, category) {
            inventory["configOptions"] = json!([value]);
        }
        if category == "model" {
            let previous: Option<String> = tx.query_row(
                "SELECT json_extract(items,'$.modelContext') FROM location_catalogs WHERE harness_id=? AND directory=? AND kind='model_inventory'",
                params![h, directory], |r| r.get(0),
            ).optional()?.flatten();
            let mut limits: serde_json::Map<String, Value> = previous
                .as_deref()
                .map(serde_json::from_str)
                .transpose()?
                .unwrap_or_default();
            if let Some(observed) = c["modelContext"].as_object() {
                limits.extend(observed.clone());
            }
            if !limits.is_empty() {
                inventory["modelContext"] = json!(limits);
            }
            inventory["modelVariants"] = model_variants(tx, h, directory, c)?;
        }
        tx.execute(
            "INSERT INTO location_catalogs VALUES(?,?,?,?)
             ON CONFLICT(harness_id,directory,kind) DO UPDATE SET items=excluded.items",
            params![h, directory, kind, inventory.to_string()],
        )?;
    }
    Ok(())
}
fn model_variants(tx: &Transaction, h: &str, directory: &str, catalog: &Value) -> Api<Value> {
    let previous: Option<String> = tx
        .query_row(
            "SELECT json_extract(items,'$.modelVariants') FROM location_catalogs
         WHERE harness_id=? AND directory=? AND kind='model_inventory'",
            params![h, directory],
            |r| r.get(0),
        )
        .optional()?
        .flatten();
    let mut variants: serde_json::Map<String, Value> = previous
        .map(|raw| serde_json::from_str(&raw))
        .transpose()?
        .unwrap_or_default();
    if let Some(probed) = catalog["modelVariants"].as_object() {
        variants.extend(probed.clone());
    }
    // An ACP effort selector describes the current model, not the whole model list.
    if let Some(model) = current(catalog, "model")
        && catalog["configOptions"].is_array()
    {
        variants.insert(model.to_owned(), json!(advertised_variants(catalog)));
    }
    Ok(json!(variants))
}

pub fn backfill_variants(tx: &Transaction) -> Api<()> {
    let mut stmt = tx.prepare(
        "SELECT harness_id,directory,catalog FROM sessions
         WHERE json_type(catalog,'$.configOptions')='array' ORDER BY updated",
    )?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let catalog: Value = serde_json::from_str(&row.get::<_, String>(2)?)?;
        if effort_option(&catalog).is_none() {
            continue;
        }
        let h: String = row.get(0)?;
        let dir: String = row.get(1)?;
        let variants = model_variants(tx, &h, &dir, &catalog)?;
        tx.execute(
            "UPDATE location_catalogs SET items=json_set(items,'$.modelVariants',json(?))
             WHERE harness_id=? AND directory=? AND kind='model_inventory'",
            params![variants.to_string(), h, dir],
        )?;
    }
    Ok(())
}

pub fn backfill(tx: &Transaction) -> Api<()> {
    let mut stmt = tx.prepare(
        "SELECT harness_id,directory,items,0 AS updated FROM location_catalogs WHERE kind='selection'
         UNION ALL
         SELECT harness_id,directory,catalog,updated FROM sessions
         WHERE json_type(catalog,'$.models') IS NOT NULL OR json_type(catalog,'$.modes') IS NOT NULL
            OR json_type(catalog,'$.configOptions') IS NOT NULL
         ORDER BY updated",
    )?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let raw: String = row.get(2)?;
        persist(
            tx,
            &row.get::<_, String>(0)?,
            &row.get::<_, String>(1)?,
            &serde_json::from_str(&raw)?,
        )?;
    }
    Ok(())
}
pub fn persist_for_session(tx: &Transaction, sid: &str, c: &Value) -> Api<()> {
    let (h, dir): (String, String) = tx.query_row(
        "SELECT harness_id,directory FROM sessions WHERE id=?",
        [sid],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )?;
    persist(tx, &h, &dir, c)
}
pub(super) fn context_limit(c: &Value, id: &str) -> Option<u64> {
    fn advertised(items: &Value, id: &str) -> Option<u64> {
        items.as_array()?.iter().find_map(|m| {
            if m["modelId"] == id || m["value"] == id {
                m["limit"]["context"]
                    .as_u64()
                    .or(m["contextWindow"].as_u64())
            } else {
                advertised(&m["options"], id)
            }
        })
    }
    c["modelContext"][id]
        .as_u64()
        .or_else(|| {
            (current(c, "model") == Some(id))
                .then(|| c["usage"]["size"].as_u64())
                .flatten()
        })
        .or_else(|| advertised(&c["models"]["availableModels"], id))
        .or_else(|| advertised(&option(c, "model")?["options"], id))
        .filter(|size| *size > 0)
}
pub fn location(db: &Connection, e: &Entry, dir: Option<&str>, kind: &str) -> Api<Value> {
    let requested = dir.filter(|s| !s.is_empty());
    let directory = requested
        .map(|d| e.directory(d).ok_or(LOCATION))
        .transpose()?;
    let first = directory
        .as_ref()
        .or(e.roots.first())
        .and_then(|p| p.to_str());
    let inventory = if kind == "agent" {
        "agent_inventory"
    } else {
        "model_inventory"
    };
    let mut stmt = db.prepare(
        "SELECT directory,items FROM location_catalogs WHERE harness_id=?1 AND kind=?2
         AND (?3 IS NULL OR directory=?3)
         ORDER BY (directory=?4) DESC,rowid DESC",
    )?;
    let mut rows = stmt.query(params![
        e.id,
        inventory,
        directory.as_ref().and_then(|d| d.to_str()),
        first
    ])?;
    let mut c = Value::Null;
    while let Some(row) = rows.next()? {
        let saved: String = row.get(0)?;
        if e.directory(&saved)
            .is_some_and(|p| p == std::path::Path::new(&saved))
        {
            c = serde_json::from_str(&row.get::<_, String>(1)?)?;
            break;
        }
    }
    let as_model = |(id, name): (String, String)| {
        let mut model = json!({"modelID":id,"providerID":model_ref(&e.id,&id)["providerID"],"name":name,"enabled":true,"status":"active"});
        if let Some(size) = context_limit(&c, &id) {
            model["limit"] = json!({"context":size});
        }
        if let Some(variants) = c["modelVariants"][&id].as_array()
            && !variants.is_empty()
        {
            model["variants"] = json!(
                variants
                    .iter()
                    .map(|id| json!({"id":id}))
                    .collect::<Vec<_>>()
            );
        }
        model
    };
    Ok(match kind {
        "agent" => json!(
            choices(&c, "mode")
                .into_iter()
                .map(|(id, name)| json!({"id":id,"name":name,"mode":"primary"}))
                .collect::<Vec<_>>()
        ),
        "model" => json!(
            choices(&c, "model")
                .into_iter()
                .map(as_model)
                .collect::<Vec<_>>()
        ),
        "default" => choices(&c, "model")
            .into_iter()
            .find(|(id, _)| Some(id.as_str()) == current(&c, "model"))
            .map(as_model)
            .unwrap_or(Value::Null),
        _ => Value::Null,
    })
}
pub fn apply(tx: &Transaction, sid: &str, u: &Value, frames: &mut Frames) -> Api<()> {
    super::workspace::session_snapshot(tx, sid, u)?;
    let mut c = for_session(tx, sid)?;
    let old = c.clone();
    match u["sessionUpdate"].as_str() {
        Some("session_info_update") => {
            if let Some(title) = u.get("title") {
                let title = title.as_str().unwrap_or("");
                if tx.execute("UPDATE sessions SET title=?,updated=max(updated,?) WHERE id=? AND local_title=0 AND title!=?",params![title,now(),sid,title])?>0{
                    frames.push(("session.renamed".into(),json!({"title":title})));
                }
            }
        }
        Some("usage_update") => {
            let previous = c["usage"]["cost"].clone();
            c["usage"] = u.clone();
            if u.get("cost").is_none() {
                c["usage"]["cost"] = previous;
            } else if let Some(amount) = usd(&u["cost"]) {
                c["cost"] = json!(amount);
            } else if u["cost"].is_null() {
                c.as_object_mut().unwrap().remove("cost");
            }
            if let Some(size) = u["size"].as_u64().filter(|size| *size > 0)
                && let Some(id) = u["modelId"]
                    .as_str()
                    .or_else(|| current(&c, "model"))
                    .map(str::to_owned)
                && c["modelContext"][&id] != size
            {
                c["modelContext"][id] = json!(size);
                frames.push(("model.updated".into(), json!({})));
            }
            frames.push(("session.message.content.updated".into(), json!({})));
        }
        Some("available_commands_update") => {
            c["availableCommands"] = u["availableCommands"].clone()
        }
        Some("current_mode_update" | "legacy_model_selection" | "config_option_update") => {
            selection_update(&mut c, u)
        }
        _ => return Ok(()),
    }
    if c != old {
        if c["availableCommands"] != old["availableCommands"]
            || choices(&c, "mode") != choices(&old, "mode")
            || current(&c, "mode") != current(&old, "mode")
        {
            frames.push(("agent.updated".into(), json!({})));
        }
        if current(&c, "mode") != current(&old, "mode") {
            frames.push(("session.agent.selected".into(), json!({})));
        }
        let selected = selected_model(&c, "");
        let model_changed = selected != selected_model(&old, "");
        let inventory_changed = choices(&c, "model") != choices(&old, "model");
        if inventory_changed
            || model_changed
            || advertised_variants(&c) != advertised_variants(&old)
        {
            frames.push(("model.updated".into(), json!({})));
        }
        if inventory_changed {
            frames.push(("provider.updated".into(), json!({})));
        }
        if model_changed {
            let harness: String =
                tx.query_row("SELECT harness_id FROM sessions WHERE id=?", [sid], |r| {
                    r.get(0)
                })?;
            frames.push((
                "session.model.selected".into(),
                json!({"model":selected_model(&c, &harness)}),
            ));
        }
        tx.execute(
            "UPDATE sessions SET catalog=? WHERE id=?",
            params![c.to_string(), sid],
        )?;
        if matches!(
            u["sessionUpdate"].as_str(),
            Some(
                "current_mode_update"
                    | "legacy_model_selection"
                    | "config_option_update"
                    | "usage_update"
            )
        ) {
            persist_for_session(tx, sid, &c)?;
        }
    }
    Ok(())
}

pub fn selection_update(c: &mut Value, update: &Value) {
    match update["sessionUpdate"].as_str() {
        Some("current_mode_update") => {
            if !c["modes"].is_object() {
                c["modes"] = json!({});
            }
            c["modes"]["currentModeId"] = update["currentModeId"].clone();
            if let Some(opts) = c["configOptions"].as_array_mut() {
                for o in opts {
                    if o["category"] == "mode" || o["id"] == "mode" {
                        o["currentValue"] = update["currentModeId"].clone();
                    }
                }
            }
        }
        Some("legacy_model_selection") => {
            if let Some(opts) = c["configOptions"].as_array_mut() {
                opts.retain(|option| {
                    !effort_alias(&option["category"]) && !effort_alias(&option["id"])
                });
            }
            c["models"]["currentModelId"] = update["modelId"].clone();
        }
        Some("config_option_update") => c["configOptions"] = update["configOptions"].clone(),
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn effort_matches_select_categories_and_option_ids() {
        for (category, id) in [
            ("thought_level", "q"),
            ("effort", "q"),
            ("other", "reasoning_effort"),
            ("other", "thinkingLevel"),
            ("intelligence", "q"),
        ] {
            let catalog = json!({"configOptions":[
                {"type":"select","category":"model","id":"engine","currentValue":"family/test"},
                {"type":"select","category":category,"id":id,"currentValue":"high",
                 "options":[{"options":[{"value":"low"},{"value":"high"},{"value":"high"}]}]}
            ]});
            assert_eq!(advertised_variants(&catalog), ["low", "high"]);
            assert_eq!(selected_model(&catalog, "h").unwrap()["variant"], "high");
        }
    }
}

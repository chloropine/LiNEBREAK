//! Shared transcript reducer for buffered history and live notifications.
use crate::store::{Api, id};
use serde_json::{Value, json};
use std::collections::HashMap;

#[derive(Clone)]
pub struct Message {
    pub native: Option<String>,
    pub body: Value,
}
#[derive(Default)]
pub struct Projection {
    pub run: Option<String>,
    pub rows: Vec<Message>,
    pub dirty: Option<usize>,
    pub reported_cost: bool,
    current: Option<usize>,
    open: Option<usize>,
    tools: HashMap<String, (usize, usize)>,
    user: Option<usize>,
    admitted: bool,
    context_usage: Option<Value>,
    echo_row: usize,
}
pub type Frames = Vec<(String, Value)>;
fn frame(out: &mut Frames, kind: &str, data: Value) {
    out.push((kind.into(), data));
}
pub fn content(block: &Value) -> String {
    block["text"]
        .as_str()
        .or(block["resource"]["text"].as_str())
        .or(block["uri"].as_str())
        .or(block["resource"]["uri"].as_str())
        .or(block["name"].as_str())
        .or(block["mimeType"].as_str())
        .unwrap_or("Attachment")
        .to_owned()
}
impl Projection {
    pub fn live(user: Value, run: String) -> Self {
        Self {
            rows: vec![Message {
                native: None,
                body: user,
            }],
            run: Some(run),
            user: Some(0),
            admitted: true,
            ..Self::default()
        }
    }
    fn close_part(&mut self, out: &mut Frames) {
        if let (Some(row), Some(index)) = (self.current, self.open.take()) {
            let msg = &self.rows[row].body;
            let p = &msg["content"][index];
            frame(
                out,
                &format!("session.{}.ended", p["type"].as_str().unwrap()),
                json!({"assistantMessageID":msg["id"],"partID":p["id"],"ordinal":p["ordinal"],"text":p["text"]}),
            );
        }
    }
    pub fn close(&mut self, out: &mut Frames, failed: bool) {
        self.close_part(out);
        if let Some(row) = self.current.take() {
            frame(
                out,
                if failed {
                    "session.step.failed"
                } else {
                    "session.step.ended"
                },
                json!({"assistantMessageID":self.rows[row].body["id"]}),
            );
        }
    }
    fn assistant(&mut self, native: Option<&str>, out: &mut Frames) -> usize {
        if let Some(i) = self.current {
            if native.is_none() || self.rows[i].native.as_deref() == native {
                return i;
            }
            if self.rows[i].native.is_none() {
                self.rows[i].native = native.map(str::to_owned);
                return i;
            }
        }
        self.close(out, false);
        self.user = None;
        if let Some(native) = native
            && let Some(i) = self
                .rows
                .iter()
                .position(|r| r.body["type"] == "assistant" && r.native.as_deref() == Some(native))
        {
            self.current = Some(i);
            return i;
        }
        let mid = id("msg");
        self.rows.push(Message {
            native: native.map(str::to_owned),
            body: json!({"id":mid,"type":"assistant","content":[]}),
        });
        let i = self.rows.len() - 1;
        self.current = Some(i);
        frame(
            out,
            "session.step.started",
            json!({"assistantMessageID":mid}),
        );
        i
    }
    pub fn steering_input(&mut self, body: Value) {
        self.echo_row = self.rows.len();
        self.user = Some(self.echo_row);
        self.admitted = true;
        self.rows.push(Message { native: None, body });
    }
    fn user_chunk(&mut self, update: &Value, out: &mut Frames) {
        let native = update["messageId"].as_str();
        self.close(out, false);
        let row = if self.admitted {
            self.echo_row
        } else if let Some(i) = self
            .user
            .filter(|i| native.is_none() || self.rows[*i].native.as_deref() == native)
        {
            i
        } else {
            self.rows.push(Message {
                native: native.map(str::to_owned),
                body: json!({"id":id("msg"),"type":"user","text":""}),
            });
            self.rows.len() - 1
        };
        self.user = Some(row);
        let msg = &mut self.rows[row];
        if msg.native.is_none() {
            msg.native = native.map(str::to_owned);
        }
        let block = &update["content"];
        // The gateway's admitted message is authoritative. Echoes bind its
        // native ID without replacing typed text, attachments, or metadata.
        if !self.admitted {
            if block["type"] == "text" {
                let chunk = block["text"].as_str().unwrap_or("");
                let old = msg.body["text"].as_str().unwrap_or("");
                msg.body["text"] = json!(format!("{old}{chunk}"));
            } else {
                let file = match block["type"].as_str() {
                    Some("image" | "audio") => {
                        json!({"uri":format!("data:{};base64,{}",block["mimeType"].as_str().unwrap_or(""),block["data"].as_str().unwrap_or("")),"mime":block["mimeType"],"data":block["data"]})
                    }
                    _ => {
                        json!({"uri":block["uri"].as_str().or(block["resource"]["uri"].as_str()).unwrap_or(""),
                        "name":block["name"],"mime":block["mimeType"],"bytes":block["size"]})
                    }
                };
                if !msg.body["files"].is_array() {
                    msg.body["files"] = json!([]);
                }
                let files = msg.body["files"].as_array_mut().unwrap();
                if !files.iter().any(|f| f["uri"] == file["uri"]) {
                    files.push(file);
                }
            }
        }
        self.dirty = Some(row);
        frame(out, "session.message.content.updated", json!({}));
    }
    fn text(&mut self, u: &Value, kind: &str, out: &mut Frames) {
        let row = self.assistant(u["messageId"].as_str(), out);
        let mid = self.rows[row].body["id"].clone();
        let delta = content(&u["content"]);
        if self
            .open
            .is_some_and(|p| self.rows[row].body["content"][p]["type"] != kind)
        {
            self.close_part(out);
        }
        let parts = self.rows[row].body["content"].as_array_mut().unwrap();
        let first = parts.is_empty();
        let idx = *self.open.get_or_insert_with(|| {
            let ordinal = parts.iter().filter(|p| p["type"] == kind).count();
            let pid = id("part");
            frame(
                out,
                &format!("session.{kind}.started"),
                json!({"assistantMessageID":mid,"partID":pid,"ordinal":ordinal}),
            );
            parts.push(json!({"type":kind,"id":pid,"ordinal":ordinal,"text":""}));
            parts.len() - 1
        });
        let part = &mut parts[idx];
        let old = part["text"].as_str().unwrap();
        part["text"] = json!(format!("{old}{delta}"));
        frame(
            out,
            &format!("session.{kind}.delta"),
            json!({"assistantMessageID":mid,"partID":part["id"],"ordinal":part["ordinal"],"delta":delta}),
        );
        if first {
            frame(
                out,
                "session.step.streamed",
                json!({"assistantMessageID":mid}),
            );
        }
        if u["content"]["type"] != "text" {
            frame(out, "session.message.content.updated", json!({}));
        }
        self.dirty = Some(row);
    }
    fn tool(&mut self, u: &Value, out: &mut Frames) {
        let Some(call) = u["toolCallId"].as_str() else {
            return;
        };
        let (row, idx) = if let Some(pair) = self.tools.get(call) {
            *pair
        } else {
            let row = self.assistant(u["messageId"].as_str(), out);
            self.close_part(out);
            let msg = &mut self.rows[row].body;
            let mid = msg["id"].clone();
            let parts = msg["content"].as_array_mut().unwrap();
            let name = u["title"].as_str().or(u["kind"].as_str()).unwrap_or("tool");
            frame(
                out,
                "session.tool.input.started",
                json!({"assistantMessageID":mid,"id":call,"name":name}),
            );
            if parts.is_empty() {
                frame(
                    out,
                    "session.step.streamed",
                    json!({"assistantMessageID":mid}),
                );
            }
            let i = parts.len();
            parts.push(json!({"type":"tool","id":call,"name":name,"state":{"status":"streaming","input":{}}}));
            self.tools.insert(call.into(), (row, i));
            (row, i)
        };
        let msg = &mut self.rows[row].body;
        let mid = msg["id"].clone();
        let part = &mut msg["content"][idx];
        if let Some(name) = u["title"].as_str() {
            part["name"] = json!(name);
        }
        let state = &mut part["state"];
        let prev = state["status"].as_str().unwrap_or("streaming").to_owned();
        let mut emit = |kind: &str, mut fields: Value| {
            fields["assistantMessageID"] = mid.clone();
            fields["id"] = json!(call);
            frame(out, kind, fields);
        };
        if let Some(delta) = u["inputDelta"].as_str() {
            emit("session.tool.input.delta", json!({"delta":delta}));
        }
        if let Some(input) = u.get("rawInput") {
            state["input"] = input.clone();
            emit(
                "session.tool.input.ended",
                json!({"text":input.to_string()}),
            );
        }
        if let Some(items) = u["content"].as_array() {
            let mut files = vec![];
            let mut output = vec![];
            for item in items {
                match item["type"].as_str() {
                    Some("diff") => {
                        let path = item["path"].as_str().unwrap_or("");
                        let diff = super::unified_diff(
                            path,
                            item["oldText"].as_str().unwrap_or(""),
                            item["newText"].as_str().unwrap_or(""),
                        );
                        files.push(json!({"file":path,"patch":diff}));
                    }
                    Some("content") => {
                        output.push(json!({"type":"text","text":content(&item["content"])}))
                    }
                    _ => (),
                }
            }
            state["content"] = json!(output);
            state["metadata"]["files"] = json!(files);
        } else if let Some(raw) = u.get("rawOutput") {
            state["content"] = json!([{"type":"text","text":raw.as_str().map(str::to_owned).unwrap_or_else(||raw.to_string())}]);
        }
        let status = match u["status"].as_str() {
            Some("in_progress") => "running",
            Some("completed") => "completed",
            Some("failed") => "error",
            _ => &prev,
        };
        if !matches!(prev.as_str(), "completed" | "error") {
            if prev == "streaming" && status != "streaming" {
                emit("session.tool.called", json!({"input":state["input"]}));
            }
            state["status"] = json!(status);
            match status {
                "completed" => emit(
                    "session.tool.success",
                    json!({"metadata":state["metadata"],"content":state["content"]}),
                ),
                "error" => {
                    let err = json!({"type":"error","message":state["content"][0]["text"].as_str().unwrap_or("Tool failed.")});
                    state["error"] = err.clone();
                    emit(
                        "session.tool.failed",
                        json!({"error":err,"metadata":state["metadata"],"content":state["content"]}),
                    );
                }
                "running" => emit(
                    "session.tool.progress",
                    json!({"metadata":state["metadata"]}),
                ),
                _ => (),
            }
        }
        self.dirty = Some(row);
        frame(out, "session.message.content.updated", json!({}));
    }
    pub fn apply(&mut self, u: &Value, out: &mut Frames) {
        self.dirty = None;
        match u["sessionUpdate"].as_str() {
            Some("user_message_chunk") => self.user_chunk(u, out),
            Some("agent_message_chunk") => self.text(u, "text", out),
            Some("agent_thought_chunk") => self.text(u, "reasoning", out),
            Some("tool_call" | "tool_call_update") => self.tool(u, out),
            _ => (),
        }
    }
    pub fn record_model(&mut self, catalog: &Value, harness: &str) {
        if let Some(row) = self.dirty.map(|i| &mut self.rows[i].body)
            && row["type"] == "assistant"
            && row.get("model").is_none()
            && let Some(model) = super::catalog::selected_model(catalog, harness)
        {
            row["model"] = model;
        }
    }
    pub fn usage(&mut self, update: &Value, catalog: &Value, harness: &str) {
        let is_snapshot = update["sessionUpdate"] == "usage_update";
        self.reported_cost |= is_snapshot && super::catalog::usd(&update["cost"]).is_some();
        if is_snapshot && update["used"].is_u64() {
            self.context_usage = Some(update.clone());
        }
        if let Some(i) = self
            .rows
            .iter()
            .rposition(|r| r.body["type"] == "assistant")
        {
            let message = &mut self.rows[i].body;
            if !is_snapshot && let Some(context) = &self.context_usage {
                super::catalog::annotate(message, context, catalog, harness);
            }
            super::catalog::annotate(message, update, catalog, harness);
            self.dirty = Some(i);
        }
    }
    pub fn persist_dirty(&self, tx: &rusqlite::Transaction, sid: &str) -> Api<()> {
        if let Some(i) = self.dirty {
            let m = &self.rows[i];
            tx.execute("INSERT INTO messages(session_id,id,body,native) VALUES(?,?,?,?)
                ON CONFLICT(session_id,id) DO UPDATE SET body=excluded.body,native=coalesce(excluded.native,messages.native)",
                rusqlite::params![sid,m.body["id"].as_str(),m.body.to_string(),m.native])?;
        }
        Ok(())
    }
}

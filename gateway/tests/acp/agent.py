#!/usr/bin/python3
"""Deterministic stdio adapter. All fixture state lives in the test workspace."""
import json
import os
from pathlib import Path
import sys
import time

profile, root = sys.argv[1:]
root = Path(root)
log = root / "rpc.jsonl"
native = None
waiting = None

def send(**msg):
    print(json.dumps({"jsonrpc": "2.0", **msg}), flush=True)

def update(kind, **fields):
    send(method="session/update", params={"sessionId": native, "update": {"sessionUpdate": kind, **fields}})

def chunk(kind, text, mid):
    update(kind, messageId=mid, content={"type":"text","text":text})

model = "family/small"
level = "low"

def catalog(selected="family/small", effort="low"):
    names = ("family/small","family/large","family/plain") if profile.startswith("variants") else ("family/small","family/large")
    options = [{"type":"select","category":"model","id":"engine","name":"Engine","currentValue":selected,
                "options":[{"value":v,"name":v} for v in names]}]
    if profile.startswith("variants") and selected!="family/plain":
        levels = ("low","medium") if selected=="family/small" else ("high","max")
        if effort not in levels:
            effort = levels[0]
        options.append({"type":"select","category":"thought_level","id":"reasoning_effort","currentValue":effort,
                        "options":[{"name":"Effort","options":[{"value":v,"name":v} for v in levels]}]})
    return {"modes":{"currentModeId":"build","availableModes":[{"id":"build","name":"Builder"},{"id":"read","name":"Reader"}]},
            "configOptions":options}

for line in sys.stdin:
    r=json.loads(line)
    if "method" not in r:
        if r["id"]=="agent-side":
            assert r["error"]["code"]==-32602
        else:
            assert "result" in r
            with (root/"answers.jsonl").open("a") as out:
                print(json.dumps(r), file=out)
            if r["id"]!="approval-keep" and waiting is not None and r["result"].get("action")!="cancel" and r["result"].get("outcome",{}).get("outcome")!="cancelled":
                send(id=waiting,result={"stopReason":"end_turn"})
                waiting=None
        continue
    method,p=r["method"],r["params"]
    with log.open("a") as out:
        print(json.dumps({"pid":os.getpid(),"method":method,"params":p}),file=out)
    if method=="initialize":
        assert p["protocolVersion"]==1 and p["clientCapabilities"]=={"elicitation":{"form":{},"url":{}}}
        assert "LB_TEST_PASSWORD" not in os.environ and "LB_TEST_BEARER" not in os.environ
        caps={"sessionCapabilities":{"list":{}}}
        if profile=="catalog":
            caps["_meta"]={"cc.linebreak/catalog":{"mcpOperations":["connect","disconnect"]}}
        if profile=="claude-catalog":
            caps["_meta"]={"claudeCode":{}}
        if profile in ("empty-opencode","delete-project"):
            caps["sessionCapabilities"]["delete"]={}
        if profile in ("antigravity-catalog","delete-project"):
            caps["sessionCapabilities"]["close"]={}
        if profile=="steer":
            caps["sessionCapabilities"]["steer"]={}
        if profile!="scanner":
            caps["loadSession"]=profile!="resume"
            caps["sessionCapabilities"]["resume"]={}
        result={"protocolVersion":2 if profile=="wrong-version" else 1,"agentCapabilities":caps}
        if profile=="attachments":
            caps["promptCapabilities"]={"image":True}
        if profile=="initialize-catalog":
            result["_meta"]={"cc.linebreak/catalog":{"skills":[{"id":"native-skill","name":"Native Skill"}]}}
        send(id=r["id"],result=result)
    elif method=="session/list":
        if profile=="auth":
            send(id=r["id"],error={"code":-32000,"message":"Authentication required"})
        elif profile=="scanner":
            send(id=r["id"],error={"code":-32601,"message":"Not implemented"})
        elif profile=="empty-opencode":
            send(id=r["id"],result={"sessions":[]})
        elif profile=="many-paginated":
            page=int(p.get("cursor","0"))
            time.sleep(0.06)
            total=2500
            start=total-page*50
            end=max(start-50,0)
            items=[
                {"sessionId":f"many-{i:04d}","cwd":str(root),"title":f"Many {i:04d}","updatedAt":1700000000000+i}
                for i in range(start-1,end-1,-1)
            ]
            if page==1 and (root/"probe-sessions").is_dir():
                for probe in sorted((root/"probe-sessions").iterdir()):
                    items.append({"sessionId":probe.name,"cwd":probe.read_text(),"title":"Probe"})
            res={"sessions":items}
            if end>0:
                res["nextCursor"]=str(page+1)
            send(id=r["id"],result=res)
        elif profile=="slow-many":
            time.sleep(4.0)
            items=[
                {"sessionId":f"slow-{i:04d}","cwd":str(root),"title":f"Slow {i:04d}","updatedAt":1700000000000+i}
                for i in range(1999,-1,-1)
            ]
            send(id=r["id"],result={"sessions":items})
        elif profile=="antigravity-catalog":
            send(id=r["id"],result={"sessions":[
                {"sessionId":p.name,"cwd":p.read_text(),"title":"Native catalog fixture"}
                for p in (root/"native-catalog-sessions").glob("*")
            ]})
        elif profile=="delete-project":
            send(id=r["id"],result={"sessions":[{"sessionId":"existing","cwd":str(root),"title":"Imported"}]})
        elif "cursor" not in p:
            send(id=r["id"],result={"sessions":[{"sessionId":("06111111-1111-4111-8111-111111111111" if profile=="codex-active-writer" else "existing"),"cwd":str(root/"sub"),"title":"Imported","updatedAt":"2025-01-02T03:04:05Z"}],"nextCursor":"page2"})
        else:
            assert p["cursor"]=="page2"
            send(id=r["id"],result={"sessions":[{"sessionId":"outside","cwd":"/","title":"Private"}]})
    elif method=="session/new":
        if profile=="auth":
            send(id=r["id"],error={"code":-32000,"message":"Authentication required"})
            continue
        native=f"created-{os.getpid()}"
        if profile=="many-paginated":
            probe_dir=root/"probe-sessions"
            probe_dir.mkdir(exist_ok=True)
            (probe_dir/native).write_text(p["cwd"])
        if profile=="antigravity-catalog":
            native=f"catalog-{os.getpid()}"
            index=root/"native-catalog-sessions"
            index.mkdir(exist_ok=True)
            (index/native).write_text(p["cwd"])
            options=catalog()["configOptions"]+[{
                "type":"select","category":"mode","id":"mode","currentValue":"build",
                "options":[{"value":"build","name":"Builder"}]
            }]
            update("config_option_update", configOptions=options)
            update("available_commands_update", availableCommands=[{"name":"explain"}])
            send(id=r["id"],result={"sessionId":native})
            continue
        if profile=="claude-catalog":
            assert p.pop("_meta")=={"claudeCode":{"emitRawSDKMessages":[{"type":"system","subtype":"init"}]}}
            send(method="_claude/sdkMessage",params={"sessionId":native,"message":{"type":"system","subtype":"init","skills":["review"],"plugins":[{"name":"git","path":"/private"}],"mcp_servers":[{"name":"issues","status":"needs-auth"}]}})
        assert p["cwd"] in (str(root),str(root/"sub")) and p["mcpServers"]==[]
        if profile=="catalog":
            update("available_commands_update",availableCommands=[],_meta={"cc.linebreak/catalog":{
                "skills":[{"id":"review","name":"Review","description":"Review code"}],
                "mcp":[{"name":"issues","status":{"status":"disabled"},"integrationID":"git","env":{"TOKEN":"private"}}],
                "integrations":[{"id":"git","name":"Git","connections":[{"type":"env","name":"GIT_KEY","value":"private"}]}]}})

        commands=[{"name":"explain","description":"Explain"}]
        if profile=="native-info":
            commands.extend([{"name":"status"},{"name":"skills"}])
        update("available_commands_update",availableCommands=commands)
        send(id=r["id"],result={"sessionId":native,**catalog()})
    elif method=="session/delete":
        assert p["sessionId"].startswith("created-") or (profile=="delete-project" and p=={"sessionId":"existing"})
        assert profile in ("empty-opencode","delete-project")
        send(id=r["id"],result={})
    elif method=="session/close":
        assert profile in ("antigravity-catalog","delete-project") and p=={"sessionId":native}
        send(id=r["id"],result={})
    elif method in ("session/load","session/resume"):
        native=p["sessionId"]
        if profile=="codex-active-writer" and not native.startswith("created-"):
            send(id=r["id"],error={"code":-32600,"message":"Invalid Request","data":{"reason":"thread_active_writer"}})
            continue
        assert p["cwd"]==str(root/"sub" if native=="existing" else root) and p["mcpServers"]==[]
        if native=="existing" and profile=="busy":
            send(id=r["id"],error={"code":-32001,"message":"Session busy"})
            continue
        if method=="session/load":
            if native=="existing":
                for i in range(2):
                    chunk("user_message_chunk","repeat","u"+str(i))
                    chunk("agent_message_chunk","answer","a"+str(i))
            elif profile=="attachments":
                history=root/"attachment-history.jsonl"
                if history.is_file():
                    for line in history.read_text().splitlines():
                        blocks=json.loads(line)
                        if (root/"codex-image-replay").exists():
                            text="".join(block["text"] for block in blocks if block["type"]=="text")
                            images="".join(f'[@image](data:{block["mimeType"]};base64,{block["data"]})' for block in blocks if block["type"]=="image")
                            chunk("user_message_chunk",text+images,"attachment-user")
                        else:
                            for block in blocks:
                                update("user_message_chunk", messageId="attachment-user", content=block)
                        chunk("agent_message_chunk","received","attachment-reply")
            elif (root/"history").is_file():
                chunk("user_message_chunk","stream","agent-user")
                chunk("agent_thought_chunk","think","agent-reply")
                chunk("agent_message_chunk","hello","agent-reply")
            if (root/"fail-load").exists():
                send(id=r["id"],error={"code":-32603,"message":"Replay failed"})
                continue
        send(id=r["id"],result=catalog())
    elif method=="session/prompt":
        assert p["sessionId"]==native
        if profile=="attachments":
            with (root/"attachment-history.jsonl").open("a") as out:
                print(json.dumps(p["prompt"]),file=out)
            if not (root/"codex-image-replay").exists():
                for block in p["prompt"]:
                    update("user_message_chunk", messageId="attachment-user", content=block)
            chunk("agent_message_chunk","received","attachment-reply")
            send(id=r["id"],result={"stopReason":"end_turn"})
            continue
        text=p["prompt"][0]["text"]
        if profile=="native-info" and text in ("/status","/skills"):
            reply = ("Plan usage: 40% used. Resets in 2 hours." if text=="/status" else "Native skills: review, explain.")
            chunk("agent_message_chunk",reply,"native-"+text[1:])
            send(id=r["id"],result={"stopReason":"end_turn"})
            continue
        if profile=="variants" and text=="native-effort-update":
            level = "high"
            update("config_option_update",configOptions=catalog(model,level)["configOptions"])
            send(id=r["id"],result={"stopReason":"end_turn"})
            continue
        if text in ("permission","permission-reject-once","permission-reject-once-keep-running","form","global","url","crash-approval","two-questions"):
            waiting=r["id"]
            if text in ("permission","crash-approval"):
                tool={"toolCallId":"call-native","kind":"edit","locations":[{"path":"file"}],"content":[{"type":"diff","path":"file","oldText":"old","newText":"new"}]}
                send(id="approval",method="session/request_permission",params={"sessionId":native,"toolCall":tool,
                    "options":[{"optionId":key,"name":key,"kind":kind} for key,kind in [("a","allow_once"),("b","allow_once"),("save","allow_always"),("never","reject_always")]]})
                if text=="crash-approval":
                    sys.exit(1)
            elif text in ("permission-reject-once","permission-reject-once-keep-running"):
                tool={"toolCallId":"call-shell","kind":"execute","rawInput":{"command":"ls"}}
                req_id="approval-keep" if text=="permission-reject-once-keep-running" else "approval"
                send(id=req_id,method="session/request_permission",params={"sessionId":native,"toolCall":tool,
                    "options":[{"optionId":key,"name":name,"kind":kind} for key,name,kind in [("yes","Yes","allow_once"),("always","Yes, always","allow_always"),("no","No","reject_once")]]})
            else:
                ctx={"requestId":waiting} if text=="global" else {"sessionId":native}
                fields={"type":"object","properties":{"label":{"type":"string","minLength":2},"how":{"type":"string","enum":["a","b"]},"paths":{"type":"array","items":{"type":"string","enum":["a","b"]}}},"required":["label"]}
                if text=="two-questions":
                    fields={"type":"object","properties":{
                        "q0":{"type":"string","title":"Next step","oneOf":[{"const":"build","title":"Build","description":"Build locally"}]},
                        "q0_custom":{"type":"string","title":"Other next step","minLength":2},
                        "q1":{"type":"string","title":"Target","anyOf":[{"const":"test","title":"Testing","description":"Test first"}]},
                        "q1_custom":{"type":"string","title":"Other target"}}}
                params={"mode":"url","url":"https://example.test/authorize","elicitationId":"consent"} if text=="url" else {"mode":"form","requestedSchema":fields}
                send(id="ask",method="elicitation/create",params={**ctx,**params,"message":"Choose target"})
            continue
        if text=="media":
            update("agent_message_chunk",content={"type":"image","mimeType":"image/png","data":"YWJj"})
            send(id=r["id"],result={"stopReason":"end_turn"})
            continue
        if text in ("codex-context","opencode-context"):
            chunk("agent_message_chunk","working","context-step")
            update("usage_update",used=88,size=100)
            chunk("agent_message_chunk","ready","context-final")
            update("usage_update",used=74,size=120)
            usage=({"inputTokens":170,"outputTokens":46,"cachedReadTokens":60,"thoughtTokens":8,"totalTokens":216}
                   if text=="opencode-context" else
                   {"inputTokens":66,"outputTokens":8,"cachedInputTokens":30,"reasoningOutputTokens":3,"totalTokens":74})
            send(id=r["id"],result={"stopReason":"end_turn","usage":usage})
            continue
        if text=="usage":
            chunk("agent_message_chunk","answer","reply-with-usage")
            update("usage_update",used=20,size=100)
            send(id=r["id"],result={"stopReason":"end_turn","usage":{"totalTokens":20,"inputTokens":12,"outputTokens":3,"thoughtTokens":1,"cachedReadTokens":4,"cost":{"amount":0.01,"currency":"USD"}}})
            continue
        if text.startswith("short-"):
            chunk("agent_message_chunk",text,text)
            send(id=r["id"],result={"stopReason":"end_turn"})
            continue
        if text in ("refusal","max_tokens","max_turn_requests"):
            chunk("agent_message_chunk","partial reply","agent-"+text)
            send(id=r["id"],result={"stopReason":text})
            continue
        if text in ("crash","malformed","wait"):
            chunk("agent_message_chunk","pending","reply")
            if text=="crash":
                sys.exit(1)
            if text=="malformed":
                print("bad stdout",flush=True)
            waiting=r["id"]
            continue
        (root/"history").touch()
        chunk("user_message_chunk",text,"agent-user")
        chunk("agent_thought_chunk","think","agent-reply")
        chunk("agent_message_chunk","hel","agent-reply")
        chunk("agent_message_chunk","lo","agent-reply")
        update("tool_call",toolCallId="native-tool",title="edit",status="pending",rawInput={"path":"file"})
        update("tool_call_update",toolCallId="native-tool",status="in_progress")
        update("tool_call_update",toolCallId="native-tool",status="completed",content=[
            {"type":"diff","path":"file","oldText":"old\n","newText":"new\n"},
            {"type":"content","content":{"type":"text","text":"done"}}])
        update("tool_call_update",toolCallId="native-tool",status="completed")
        update("session_info_update",title="Updated")
        update("usage_update",used=20,size=100,cost={"amount":0.02,"currency":"USD"})
        send(id="agent-side",method="session/request_permission",params={"sessionId":native})
        send(id=r["id"],result={"stopReason":"end_turn"})
    elif method in ("_cc.linebreak/mcp/connect","_cc.linebreak/mcp/disconnect"):
        assert profile=="catalog" and p=={"name":"issues","cwd":str(root)}
        state="connected" if method.endswith("/connect") else "disabled"
        send(id=r["id"],result={"_meta":{"cc.linebreak/catalog":{"mcp":[{"name":"issues","status":{"status":state},"integrationID":"git"}]}}})
    elif method=="session/steer":
        assert profile=="steer" and waiting is not None
        chunk("user_message_chunk",p["prompt"][0]["text"],"native-steer")
        send(id=r["id"],result={})
    elif method=="session/cancel":
        assert waiting is not None and "id" not in r
        send(id=waiting,result={"stopReason":"cancelled"})
        waiting=None
    elif method=="session/set_mode":
        assert p["modeId"]=="read"
        send(id=r["id"],result={})
    elif method=="session/set_config_option":
        if p["configId"]=="reasoning_effort":
            assert profile=="variants" and model in ("family/small","family/large")
            assert p["value"] in (("low","medium") if model=="family/small" else ("high","max"))
            level=p["value"]
        else:
            assert p["configId"]=="engine"
            model=p["value"]
            level="low" if model=="family/small" else "high"
        changed=catalog(model,level)
        if profile=="variants-event":
            update("config_option_update",configOptions=changed["configOptions"])
            changed={}
        send(id=r["id"],result=changed)
    else:
        send(id=r["id"],error={"code":-32601,"message":"Not implemented"})

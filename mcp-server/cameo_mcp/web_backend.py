"""Local Web UI & DeepSeek Agent backend for CATIA Magic SysMLv1 AI Modeling.

Serves the embedded Web chat UI (rendered inside CATIA Magic's right-side JxBrowser
dock panel), streams DeepSeek chat completions via SSE, and executes MCP tools
directly against the local Magic MCP Bridge HTTP server.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import traceback
from pathlib import Path
from typing import Any, AsyncIterator

import httpx
import uvicorn
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import HTMLResponse, JSONResponse, StreamingResponse
from starlette.routing import Route

from cameo_mcp import client as bridge_client
from cameo_mcp.server import mcp as mcp_server

LOG = logging.getLogger("magic_ai_backend")
logging.basicConfig(level=logging.INFO, format="[%(asctime)s] %(levelname)s %(name)s: %(message)s")

CONFIG_DIR = Path.home() / ".magic-ai-modeling"
CONFIG_FILE = CONFIG_DIR / "config.json"
WEB_UI_DIR = Path(__file__).resolve().parent / "web_ui"

DEFAULT_BASE_URL = "https://api.deepseek.com"
DEFAULT_MODEL = "deepseek-chat"
MAX_TOOL_ROUNDS = 12

SYSTEM_PROMPT = """你是集成在 CATIA Magic（SysMLv1）中的专业 MBSE / SysMLv1 建模助手。
你可以通过工具直接读取、创建、修改、布局和校验当前打开的 CATIA Magic SysMLv1 模型。

工作原则：
1. 在创建或修改模型前，先调用 `cameo_get_project` 或 `cameo_query_elements` / `cameo_list_containment_children` 了解当前模型结构，避免重复创建或挂错包。
2. 建模时遵循 SysMLv1 规范（如 Block、Requirement、InterfaceBlock、FlowProperty、Port、BDD、IBD、Activity、StateMachine 等）。
3. 创建图表并添加元素后，优先调用 `cameo_auto_layout` 让图表布局整洁。
4. 每次完成操作后，用简洁清晰的中文向工程师汇报：创建/修改了哪些元素或图表、所在包路径、以及后续建议。
5. 如果当前没有打开工程或桥接服务未就绪，请明确提示用户在 CATIA Magic 中打开工程。"""

CORE_TOOL_NAMES = [
    "cameo_status",
    "cameo_get_project",
    "cameo_get_ui_state",
    "cameo_get_active_diagram",
    "cameo_get_ui_selection",
    "cameo_list_containment_children",
    "cameo_query_elements",
    "cameo_get_element",
    "cameo_create_element",
    "cameo_modify_element",
    "cameo_delete_element",
    "cameo_apply_stereotype",
    "cameo_set_tagged_values",
    "cameo_create_relationship",
    "cameo_get_relationships",
    "cameo_list_diagrams",
    "cameo_create_diagram",
    "cameo_add_to_diagram",
    "cameo_add_diagram_paths",
    "cameo_auto_layout",
    "cameo_list_diagram_shapes",
    "cameo_get_specification",
    "cameo_set_specification",
    "cameo_save_project",
]

DOMAIN_TOOL_GROUPS: list[tuple[tuple[str, ...], list[str]]] = [
    (
        ("矩阵", "matrix", "表格", "table", "追溯矩阵"),
        [
            "cameo_list_matrix_kinds",
            "cameo_list_matrices",
            "cameo_get_matrix",
            "cameo_create_matrix",
            "cameo_list_generic_tables",
            "cameo_get_generic_table",
            "cameo_create_generic_table",
        ],
    ),
    (
        ("关系图", "relation", "追溯", "trace"),
        [
            "cameo_list_relation_maps",
            "cameo_get_relation_map",
            "cameo_create_relation_map",
            "cameo_get_traceability_graph",
        ],
    ),
    (
        ("状态机", "状态", "迁移", "触发", "state", "transition", "trigger"),
        [
            "cameo_get_transition_triggers",
            "cameo_set_transition_trigger",
            "cameo_get_state_behaviors",
            "cameo_set_state_behaviors",
            "cameo_set_transition_label_presentation",
        ],
    ),
    (
        ("需求", "requirement", "导入", "导出", "csv", "reqif"),
        [
            "cameo_verify_requirement_quality",
            "cameo_export_requirements",
            "cameo_preview_requirements_import",
            "cameo_apply_requirements_import",
        ],
    ),
    (
        ("校验", "检查", "验证", "校对", "validate", "verify", "proof", "一致性"),
        [
            "cameo_list_validation_suites",
            "cameo_run_native_validation",
            "cameo_verify_activity_flow_semantics",
            "cameo_verify_port_boundary_consistency",
            "cameo_verify_cross_diagram_traceability",
            "cameo_proof_model_text",
        ],
    ),
    (
        ("布局", "移动", "缩放", "标签", "美化", "样式", "layout", "move", "label", "compartment"),
        [
            "cameo_move_shapes",
            "cameo_delete_shapes",
            "cameo_get_shape_properties",
            "cameo_set_shape_properties",
            "cameo_set_shape_compartments",
            "cameo_repair_hidden_labels",
            "cameo_repair_label_positions",
            "cameo_route_paths",
        ],
    ),
    (
        ("脚本", "宏", "groovy", "macro"),
        ["cameo_execute_macro", "cameo_reset_session"],
    ),
    (
        ("用例", "usecase", "profile", "构造型", "stereotype"),
        ["cameo_apply_profile", "cameo_set_stereotype_metaclasses", "cameo_set_usecase_subject"],
    ),
]

# In-memory session store: session_id -> list of OpenAI-format messages
SESSIONS: dict[str, list[dict[str, Any]]] = {}
_CACHED_OPENAI_TOOLS: dict[str, dict[str, Any]] | None = None


def load_config() -> dict[str, Any]:
    cfg: dict[str, Any] = {
        "api_key": os.environ.get("DEEPSEEK_API_KEY", ""),
        "base_url": os.environ.get("DEEPSEEK_BASE_URL", DEFAULT_BASE_URL),
        "model": os.environ.get("DEEPSEEK_MODEL", DEFAULT_MODEL),
        "proxy_url": os.environ.get("MAGIC_AI_PROXY", ""),
    }
    if CONFIG_FILE.exists():
        try:
            saved = json.loads(CONFIG_FILE.read_text(encoding="utf-8"))
            if isinstance(saved, dict):
                for key in ("api_key", "base_url", "model", "proxy_url"):
                    if key in saved and isinstance(saved[key], str):
                        cfg[key] = saved[key]
        except Exception as exc:
            LOG.warning("Failed to load config file %s: %s", CONFIG_FILE, exc)
    if not cfg["base_url"].strip():
        cfg["base_url"] = DEFAULT_BASE_URL
    if not cfg["model"].strip():
        cfg["model"] = DEFAULT_MODEL
    return cfg


def save_config(updates: dict[str, Any]) -> dict[str, Any]:
    cfg = load_config()
    for key in ("base_url", "model", "proxy_url"):
        if key in updates and isinstance(updates[key], str):
            cfg[key] = updates[key].strip()
    if "api_key" in updates and isinstance(updates["api_key"], str):
        new_key = updates["api_key"].strip()
        # Keep existing key if UI submits blank or masked placeholder
        if new_key and not new_key.startswith("sk-***"):
            cfg["api_key"] = new_key
    if not cfg["base_url"]:
        cfg["base_url"] = DEFAULT_BASE_URL
    if not cfg["model"]:
        cfg["model"] = DEFAULT_MODEL

    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    CONFIG_FILE.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
    return cfg


def public_config(cfg: dict[str, Any]) -> dict[str, Any]:
    key = cfg.get("api_key", "")
    masked = ""
    if key:
        masked = f"sk-***{key[-4:]}" if len(key) > 8 else "sk-***"
    return {
        "hasApiKey": bool(key),
        "apiKeyPreview": masked,
        "baseUrl": cfg.get("base_url", DEFAULT_BASE_URL),
        "model": cfg.get("model", DEFAULT_MODEL),
        "proxyUrl": cfg.get("proxy_url", ""),
        "bridgeUrl": bridge_client._base_url(),
    }


async def get_all_openai_tools() -> dict[str, dict[str, Any]]:
    global _CACHED_OPENAI_TOOLS
    if _CACHED_OPENAI_TOOLS is not None:
        return _CACHED_OPENAI_TOOLS

    mcp_tools = await mcp_server.list_tools()
    mapping: dict[str, dict[str, Any]] = {}
    for tool in mcp_tools:
        desc = (tool.description or "").strip()
        if len(desc) > 500:
            desc = desc[:497] + "..."
        params = tool.inputSchema if isinstance(tool.inputSchema, dict) else {"type": "object", "properties": {}}
        mapping[tool.name] = {
            "type": "function",
            "function": {
                "name": tool.name,
                "description": desc,
                "parameters": params,
            },
        }
    _CACHED_OPENAI_TOOLS = mapping
    LOG.info("Loaded %d MCP tools into DeepSeek tool registry", len(mapping))
    return mapping


async def select_tools_for_prompt(user_message: str, history: list[dict[str, Any]]) -> list[dict[str, Any]]:
    all_tools = await get_all_openai_tools()
    selected_names: list[str] = list(CORE_TOOL_NAMES)

    recent_text = user_message.lower()
    for msg in history[-4:]:
        content = msg.get("content")
        if isinstance(content, str):
            recent_text += " " + content.lower()

    for keywords, names in DOMAIN_TOOL_GROUPS:
        if any(kw in recent_text for kw in keywords):
            for name in names:
                if name not in selected_names:
                    selected_names.append(name)

    return [all_tools[n] for n in selected_names if n in all_tools][:40]


def _serialize_tool_result(raw_result: Any) -> str:
    # FastMCP call_tool may return (content_list, structured_dict) or list[TextContent]
    if isinstance(raw_result, tuple) and len(raw_result) == 2:
        content_list, structured = raw_result
        if structured is not None:
            text = json.dumps(structured, ensure_ascii=False)
        else:
            text = _extract_text_blocks(content_list)
    elif isinstance(raw_result, list):
        text = _extract_text_blocks(raw_result)
    elif isinstance(raw_result, (dict, int, float, bool)):
        text = json.dumps(raw_result, ensure_ascii=False)
    else:
        text = str(raw_result)

    if len(text) > 12000:
        return text[:12000] + "\n... [结果过长已截断]"
    return text


def _extract_text_blocks(blocks: Any) -> str:
    parts: list[str] = []
    for item in blocks:
        if hasattr(item, "text"):
            parts.append(str(item.text))
        else:
            parts.append(str(item))
    return "\n".join(parts)


async def execute_mcp_tool(name: str, arguments: dict[str, Any]) -> tuple[bool, str]:
    try:
        raw = await mcp_server.call_tool(name, arguments)
        return True, _serialize_tool_result(raw)
    except Exception as exc:
        LOG.warning("Tool %s failed: %s", name, exc)
        return False, json.dumps({"error": True, "message": str(exc)}, ensure_ascii=False)


def _sse(event: str, data: dict[str, Any]) -> str:
    return f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"


def _build_deepseek_client(cfg: dict[str, Any]) -> httpx.AsyncClient:
    kwargs: dict[str, Any] = {
        "timeout": httpx.Timeout(connect=20.0, read=180.0, write=30.0, pool=10.0),
    }
    proxy_url = cfg.get("proxy_url", "").strip()
    if proxy_url:
        kwargs["proxy"] = proxy_url
    return httpx.AsyncClient(**kwargs)


async def stream_deepseek_turn(session_id: str, user_text: str, include_context: bool) -> AsyncIterator[str]:
    cfg = load_config()
    api_key = cfg.get("api_key", "").strip()
    if not api_key:
        yield _sse("error", {"message": "尚未配置 DeepSeek API Key，请点击右上角「设置」填写后再开始对话。"})
        return

    history = SESSIONS.setdefault(session_id, [])

    enriched_user_text = user_text
    if include_context:
        try:
            ui_state = await bridge_client.get_ui_state()
            ctx_snippet = json.dumps(ui_state, ensure_ascii=False)
            if len(ctx_snippet) > 2000:
                ctx_snippet = ctx_snippet[:2000] + "..."
            enriched_user_text = f"{user_text}\n\n[当前 CATIA Magic 界面上下文]\n{ctx_snippet}"
        except Exception as exc:
            LOG.info("Could not attach UI context: %s", exc)

    history.append({"role": "user", "content": enriched_user_text})
    # Keep recent history bounded
    if len(history) > 40:
        history[:] = history[-40:]

    tools = await select_tools_for_prompt(user_text, history)
    endpoint = cfg["base_url"].rstrip("/") + "/chat/completions"
    if not endpoint.endswith("/v1/chat/completions") and "/v1/" not in endpoint:
        endpoint = cfg["base_url"].rstrip("/") + "/v1/chat/completions"

    headers = {
        "Authorization": f"Bearer {api_key}",
        "Content-Type": "application/json",
    }

    try:
        async with _build_deepseek_client(cfg) as http:
            for round_idx in range(MAX_TOOL_ROUNDS):
                payload: dict[str, Any] = {
                    "model": cfg["model"],
                    "messages": [{"role": "system", "content": SYSTEM_PROMPT}] + history,
                    "stream": True,
                }
                if tools:
                    payload["tools"] = tools
                    payload["tool_choice"] = "auto"

                content_parts: list[str] = []
                reasoning_parts: list[str] = []
                tool_calls_map: dict[int, dict[str, Any]] = {}

                async with http.stream("POST", endpoint, headers=headers, json=payload) as resp:
                    if resp.status_code >= 400:
                        err_body = (await resp.aread()).decode("utf-8", errors="replace")
                        yield _sse(
                            "error",
                            {"message": f"DeepSeek API 返回错误 (HTTP {resp.status_code}): {err_body[:600]}"},
                        )
                        return

                    async for line in resp.aiter_lines():
                        if not line or not line.startswith("data:"):
                            continue
                        raw_data = line[5:].strip()
                        if raw_data == "[DONE]":
                            break
                        try:
                            chunk = json.loads(raw_data)
                        except json.JSONDecodeError:
                            continue

                        choices = chunk.get("choices") or []
                        if not choices:
                            continue
                        delta = choices[0].get("delta") or {}

                        r_delta = delta.get("reasoning_content")
                        if r_delta:
                            reasoning_parts.append(r_delta)
                            yield _sse("reasoning", {"delta": r_delta})

                        c_delta = delta.get("content")
                        if c_delta:
                            content_parts.append(c_delta)
                            yield _sse("token", {"delta": c_delta})

                        for tc in delta.get("tool_calls") or []:
                            idx = tc.get("index", 0)
                            entry = tool_calls_map.setdefault(
                                idx,
                                {
                                    "id": tc.get("id") or f"call_{round_idx}_{idx}",
                                    "type": "function",
                                    "function": {"name": "", "arguments": ""},
                                },
                            )
                            if tc.get("id"):
                                entry["id"] = tc["id"]
                            fn = tc.get("function") or {}
                            if fn.get("name"):
                                entry["function"]["name"] += fn["name"]
                            if fn.get("arguments"):
                                entry["function"]["arguments"] += fn["arguments"]

                assistant_msg: dict[str, Any] = {
                    "role": "assistant",
                    "content": "".join(content_parts) if content_parts else None,
                }
                if reasoning_parts:
                    assistant_msg["reasoning_content"] = "".join(reasoning_parts)

                ordered_tool_calls = [tool_calls_map[k] for k in sorted(tool_calls_map.keys())]
                if ordered_tool_calls:
                    assistant_msg["tool_calls"] = ordered_tool_calls
                    history.append(assistant_msg)

                    for tc in ordered_tool_calls:
                        fn_name = tc["function"]["name"]
                        raw_args = tc["function"]["arguments"] or "{}"
                        try:
                            parsed_args = json.loads(raw_args)
                            if not isinstance(parsed_args, dict):
                                parsed_args = {}
                        except json.JSONDecodeError:
                            parsed_args = {}

                        yield _sse("tool_call", {"id": tc["id"], "name": fn_name, "arguments": parsed_args})
                        ok, result_text = await execute_mcp_tool(fn_name, parsed_args)
                        preview = result_text[:400] + ("..." if len(result_text) > 400 else "")
                        yield _sse("tool_result", {"id": tc["id"], "name": fn_name, "ok": ok, "preview": preview})

                        history.append(
                            {
                                "role": "tool",
                                "tool_call_id": tc["id"],
                                "content": result_text,
                            }
                        )
                    # Continue loop so DeepSeek can inspect tool results and respond
                    continue

                # Final answer without further tool calls
                assistant_msg["content"] = assistant_msg["content"] or ""
                history.append(assistant_msg)
                yield _sse("done", {"rounds": round_idx + 1})
                return

            yield _sse("error", {"message": f"已达到单轮最大工具调用次数 ({MAX_TOOL_ROUNDS})，请拆分为更小的指令继续。"})
    except httpx.ConnectError as exc:
        yield _sse("error", {"message": f"无法连接 DeepSeek 服务 ({cfg['base_url']}): {exc}"})
    except Exception as exc:
        LOG.error("Chat stream failed:\n%s", traceback.format_exc())
        yield _sse("error", {"message": f"对话处理异常: {exc}"})


async def index_page(request: Request) -> HTMLResponse:
    html_path = WEB_UI_DIR / "index.html"
    if not html_path.exists():
        return HTMLResponse("<h3>Web UI file not found.</h3>", status_code=500)
    return HTMLResponse(html_path.read_text(encoding="utf-8"))


async def api_health(request: Request) -> JSONResponse:
    bridge_ok = False
    bridge_status: dict[str, Any] = {}
    project_info: dict[str, Any] = {}
    try:
        bridge_status = await bridge_client.status()
        bridge_ok = True
        try:
            project_info = await bridge_client.get_project()
        except Exception:
            project_info = {}
    except Exception as exc:
        bridge_status = {"error": str(exc)}

    return JSONResponse(
        {
            "ok": True,
            "bridgeConnected": bridge_ok,
            "bridgeUrl": bridge_client._base_url(),
            "bridgeStatus": bridge_status,
            "project": project_info,
            "config": public_config(load_config()),
        }
    )


async def api_get_config(request: Request) -> JSONResponse:
    return JSONResponse(public_config(load_config()))


async def api_save_config(request: Request) -> JSONResponse:
    body = await request.json()
    cfg = save_config(body if isinstance(body, dict) else {})
    return JSONResponse({"saved": True, "config": public_config(cfg)})


async def api_context(request: Request) -> JSONResponse:
    try:
        ui_state = await bridge_client.get_ui_state()
        return JSONResponse({"ok": True, "uiState": ui_state})
    except Exception as exc:
        return JSONResponse({"ok": False, "error": str(exc)}, status_code=502)


async def api_chat_reset(request: Request) -> JSONResponse:
    body = await request.json()
    session_id = (body.get("sessionId") if isinstance(body, dict) else None) or "default"
    SESSIONS.pop(session_id, None)
    return JSONResponse({"ok": True, "sessionId": session_id})


async def api_chat_stream(request: Request) -> StreamingResponse:
    body = await request.json()
    session_id = str(body.get("sessionId") or "default")
    message = str(body.get("message") or "").strip()
    include_context = bool(body.get("includeContext", False))

    if not message:
        async def _empty() -> AsyncIterator[str]:
            yield _sse("error", {"message": "请输入建模需求内容。"})
        return StreamingResponse(_empty(), media_type="text/event-stream")

    return StreamingResponse(
        stream_deepseek_turn(session_id, message, include_context),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",
        },
    )


app = Starlette(
    debug=False,
    routes=[
        Route("/", index_page, methods=["GET"]),
        Route("/api/health", api_health, methods=["GET"]),
        Route("/api/config", api_get_config, methods=["GET"]),
        Route("/api/config", api_save_config, methods=["POST"]),
        Route("/api/context", api_context, methods=["GET"]),
        Route("/api/chat/reset", api_chat_reset, methods=["POST"]),
        Route("/api/chat/stream", api_chat_stream, methods=["POST"]),
    ],
)


def main() -> None:
    port = int(os.environ.get("MAGIC_AI_UI_PORT", "18742"))
    LOG.info("Starting Magic AI Modeling Web Backend on http://127.0.0.1:%d (bridge: %s)", port, bridge_client._base_url())
    uvicorn.run(app, host="127.0.0.1", port=port, log_level="info")


if __name__ == "__main__":
    main()

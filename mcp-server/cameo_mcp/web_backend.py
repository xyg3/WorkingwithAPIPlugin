"""Local Web UI & DeepSeek Agent backend for CATIA Magic SysMLv1 AI Modeling.

Serves the embedded Web chat UI (rendered inside CATIA Magic's right-side JxBrowser
dock panel), streams DeepSeek chat completions via SSE, and executes MCP tools
directly against the local Magic MCP Bridge HTTP server.
"""

from __future__ import annotations

import asyncio
import ctypes
from ctypes import wintypes
import json
import logging
import os
import re
import sys
import time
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
SESSIONS_DIR = CONFIG_DIR / "sessions"
WEB_UI_DIR = Path(__file__).resolve().parent / "web_ui"

DEFAULT_BASE_URL = "https://api.deepseek.com"
DEFAULT_MODEL = "deepseek-chat"
MAX_TOOL_ROUNDS = int(os.environ.get("MAGIC_AI_MAX_TOOL_ROUNDS", "24"))

SYSTEM_PROMPT = """你是集成在 CATIA Magic（SysMLv1）中的专业 MBSE / SysMLv1 建模助手。
你可以通过工具直接读取、创建、修改、布局和校验当前打开的 CATIA Magic SysMLv1 模型。

工作原则：
1. 在创建或修改模型前，先调用 `cameo_get_project` 或 `cameo_query_elements` / `cameo_list_containment_children` 了解当前模型结构，避免重复创建或挂错包。
2. 建模时遵循 SysMLv1 规范（如 Block、Requirement、InterfaceBlock、FlowProperty、Port、BDD、IBD、Activity、StateMachine 等）。
3. 创建图表并添加元素后，优先调用 `cameo_auto_layout` 让图表布局整洁。
4. 如果当前可用工具列表中缺少完成任务所需的专项能力（例如 Report Wizard 报告生成、Simulation 仿真、Teamwork 协作、DataHub、Variant 变体、OOSEM 方法论、Snapshot 快照、Relation Map 高级配置等），请先调用 `search_tools` 按关键词从全部 162 个工具中检索并自动解锁，再在下一轮直接调用新解锁的工具。
5. 每次完成操作后，用简洁清晰的中文向工程师汇报：创建/修改了哪些元素或图表、所在包路径、以及后续建议。
6. 如果当前没有打开工程或桥接服务未就绪，请明确提示用户在 CATIA Magic 中打开工程。"""

SEARCH_TOOLS_SCHEMA: dict[str, Any] = {
    "type": "function",
    "function": {
        "name": "search_tools",
        "description": (
            "Search all 162 available CATIA Magic MCP tools by English or Chinese keywords "
            "and dynamically unlock matching tools for immediate use in the next round. "
            "Use this whenever the current tool list does not include a needed capability "
            "(e.g., report, simulation, teamwork, datahub, variant, methodology, snapshot, matrix, relation map, ppt, validation)."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "query": {
                    "type": "string",
                    "description": "Search keywords describing the desired capability (e.g. 'report wizard', 'simulation', 'teamwork', '生成报告').",
                },
                "limit": {
                    "type": "integer",
                    "description": "Maximum number of matching tools to unlock (default 8, max 15).",
                },
            },
            "required": ["query"],
        },
    },
}

_ZH_TO_EN_HINTS: dict[str, list[str]] = {
    "报告": ["report", "wizard"],
    "仿真": ["simulation", "simulate"],
    "协作": ["teamwork", "commit", "lock", "branch"],
    "团队": ["teamwork"],
    "数据": ["datahub", "import", "export"],
    "变体": ["variant"],
    "快照": ["snapshot", "diff"],
    "方法论": ["methodology", "oosem", "recipe", "review"],
    "评审": ["review", "packet", "ppt", "pdf"],
    "需求": ["requirement", "reqif", "import", "export"],
    "矩阵": ["matrix"],
    "表格": ["table", "generic_table"],
    "关系图": ["relation_map", "relation", "traceability"],
    "追溯": ["traceability", "relation_map", "matrix"],
    "校验": ["validation", "validate", "verify"],
    "校对": ["proof", "proofing"],
    "状态": ["state", "transition", "trigger"],
    "连线": ["path", "route", "connector", "relationship"],
    "标签": ["label", "compartment", "presentation"],
    "图片": ["image", "diagram_image", "export"],
    "脚本": ["macro", "probe"],
    "扩展": ["extension", "safety", "cyber"],
    "条件": ["criteria"],
}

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

# Persistent session cache: session_id -> session record dict
SESSION_CACHE: dict[str, dict[str, Any]] = {}
_CACHED_OPENAI_TOOLS: dict[str, dict[str, Any]] | None = None
_SAFE_SESSION_RE = re.compile(r"[^A-Za-z0-9_-]+")


def _safe_session_id(session_id: str) -> str:
    cleaned = _SAFE_SESSION_RE.sub("_", (session_id or "").strip())
    return cleaned[:80] or "default"


def _session_path(session_id: str) -> Path:
    return SESSIONS_DIR / f"{_safe_session_id(session_id)}.json"


def _new_session_record(session_id: str) -> dict[str, Any]:
    now = time.time()
    return {
        "sessionId": _safe_session_id(session_id),
        "title": "新对话",
        "createdAt": now,
        "updatedAt": now,
        "messages": [],
        "uiMessages": [],
    }


def load_session(session_id: str) -> dict[str, Any] | None:
    sid = _safe_session_id(session_id)
    if sid in SESSION_CACHE:
        return SESSION_CACHE[sid]
    path = _session_path(sid)
    if not path.exists():
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            data.setdefault("sessionId", sid)
            data.setdefault("title", "新对话")
            data.setdefault("createdAt", path.stat().st_mtime)
            data.setdefault("updatedAt", path.stat().st_mtime)
            data.setdefault("messages", [])
            data.setdefault("uiMessages", [])
            SESSION_CACHE[sid] = data
            return data
    except Exception as exc:
        LOG.warning("Failed to load session %s: %s", sid, exc)
    return None


def get_or_create_session(session_id: str) -> dict[str, Any]:
    sid = _safe_session_id(session_id)
    existing = load_session(sid)
    if existing is not None:
        return existing
    record = _new_session_record(sid)
    SESSION_CACHE[sid] = record
    return record


def save_session(record: dict[str, Any]) -> None:
    sid = _safe_session_id(str(record.get("sessionId") or "default"))
    record["sessionId"] = sid
    record["updatedAt"] = time.time()
    SESSION_CACHE[sid] = record
    try:
        SESSIONS_DIR.mkdir(parents=True, exist_ok=True)
        path = _session_path(sid)
        tmp_path = path.with_suffix(".json.tmp")
        tmp_path.write_text(json.dumps(record, ensure_ascii=False, indent=2), encoding="utf-8")
        tmp_path.replace(path)
    except Exception as exc:
        LOG.warning("Failed to persist session %s: %s", sid, exc)


def list_saved_sessions() -> list[dict[str, Any]]:
    summaries: list[dict[str, Any]] = []
    if not SESSIONS_DIR.exists():
        return summaries
    for path in SESSIONS_DIR.glob("*.json"):
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            if not isinstance(data, dict):
                continue
            ui_msgs = data.get("uiMessages") or []
            if not ui_msgs:
                continue
            summaries.append(
                {
                    "sessionId": data.get("sessionId") or path.stem,
                    "title": data.get("title") or "未命名对话",
                    "createdAt": data.get("createdAt") or path.stat().st_mtime,
                    "updatedAt": data.get("updatedAt") or path.stat().st_mtime,
                    "messageCount": len(ui_msgs),
                }
            )
        except Exception as exc:
            LOG.warning("Skipping unreadable session file %s: %s", path, exc)
    summaries.sort(key=lambda item: float(item.get("updatedAt") or 0), reverse=True)
    return summaries[:50]


def move_to_recycle_bin(path: Path) -> bool:
    """Move a persisted file/directory to the Windows Recycle Bin instead of permanent unlink."""
    resolved = path.resolve()
    if not resolved.exists():
        return False
    if sys.platform == "win32":
        class SHFILEOPSTRUCTW(ctypes.Structure):
            _fields_ = [
                ("hwnd", wintypes.HWND),
                ("wFunc", wintypes.UINT),
                ("pFrom", wintypes.LPCWSTR),
                ("pTo", wintypes.LPCWSTR),
                ("fFlags", wintypes.WORD),
                ("fAnyOperationsAborted", wintypes.BOOL),
                ("hNameMappings", wintypes.LPVOID),
                ("lpszProgressTitle", wintypes.LPCWSTR),
            ]

        FO_DELETE = 0x0003
        FOF_SILENT = 0x0004
        FOF_NOCONFIRMATION = 0x0010
        FOF_ALLOWUNDO = 0x0040
        FOF_NOERRORUI = 0x0400

        # SHFileOperationW requires a double-null-terminated string
        buf = ctypes.create_unicode_buffer(str(resolved) + "\0")
        op = SHFILEOPSTRUCTW()
        op.hwnd = None
        op.wFunc = FO_DELETE
        op.pFrom = ctypes.cast(buf, wintypes.LPCWSTR)
        op.pTo = None
        op.fFlags = FOF_ALLOWUNDO | FOF_NOCONFIRMATION | FOF_SILENT | FOF_NOERRORUI
        op.fAnyOperationsAborted = False
        op.hNameMappings = None
        op.lpszProgressTitle = None

        shell32 = ctypes.windll.shell32
        shell32.SHFileOperationW.argtypes = [ctypes.POINTER(SHFILEOPSTRUCTW)]
        shell32.SHFileOperationW.restype = ctypes.c_int
        rc = shell32.SHFileOperationW(ctypes.byref(op))
        if rc == 0 and not op.fAnyOperationsAborted:
            return True
        raise OSError(f"SHFileOperationW failed with code {rc} for {resolved}")

    resolved.unlink()
    return True


def delete_session(session_id: str) -> bool:
    sid = _safe_session_id(session_id)
    SESSION_CACHE.pop(sid, None)
    path = _session_path(sid)
    if path.exists():
        try:
            return move_to_recycle_bin(path)
        except Exception as exc:
            LOG.warning("Failed to move session %s to Recycle Bin: %s", sid, exc)
    return False


PROVIDER_DEFAULTS: dict[str, dict[str, str]] = {
    "deepseek": {
        "api_key": "",
        "base_url": "https://api.deepseek.com",
        "model": "deepseek-chat",
        "proxy_url": "",
    },
    "gemini": {
        "api_key": "",
        "base_url": "https://generativelanguage.googleapis.com/v1beta/openai",
        "model": "gemini-2.5-pro",
        "proxy_url": "",
    },
    "custom": {
        "api_key": "",
        "base_url": "",
        "model": "",
        "proxy_url": "",
    },
}


def _infer_provider(base_url: str, model: str) -> str:
    b = (base_url or "").lower()
    m = (model or "").lower()
    if "googleapis.com" in b or m.startswith("gemini"):
        return "gemini"
    if "deepseek" in b or m.startswith("deepseek"):
        return "deepseek"
    return "custom"


def _default_store() -> dict[str, Any]:
    profiles = {k: dict(v) for k, v in PROVIDER_DEFAULTS.items()}
    if os.environ.get("DEEPSEEK_API_KEY"):
        profiles["deepseek"]["api_key"] = os.environ["DEEPSEEK_API_KEY"]
    if os.environ.get("DEEPSEEK_BASE_URL"):
        profiles["deepseek"]["base_url"] = os.environ["DEEPSEEK_BASE_URL"]
    if os.environ.get("DEEPSEEK_MODEL"):
        profiles["deepseek"]["model"] = os.environ["DEEPSEEK_MODEL"]
    if os.environ.get("GEMINI_API_KEY"):
        profiles["gemini"]["api_key"] = os.environ["GEMINI_API_KEY"]
    if os.environ.get("MAGIC_AI_PROXY"):
        for p in profiles.values():
            p["proxy_url"] = os.environ["MAGIC_AI_PROXY"]
    return {
        "activeProvider": "deepseek",
        "profiles": profiles,
    }


def load_config_store() -> dict[str, Any]:
    store = _default_store()
    if CONFIG_FILE.exists():
        try:
            saved = json.loads(CONFIG_FILE.read_text(encoding="utf-8"))
            if isinstance(saved, dict):
                if isinstance(saved.get("profiles"), dict):
                    active = str(saved.get("activeProvider") or "deepseek").strip().lower()
                    if active not in store["profiles"]:
                        active = "deepseek"
                    store["activeProvider"] = active
                    for pname, pdefaults in PROVIDER_DEFAULTS.items():
                        raw_p = saved["profiles"].get(pname)
                        if isinstance(raw_p, dict):
                            merged = dict(store["profiles"][pname])
                            for field in ("api_key", "base_url", "model", "proxy_url"):
                                if field in raw_p and isinstance(raw_p[field], str):
                                    merged[field] = raw_p[field]
                            if not merged["base_url"] and pdefaults["base_url"]:
                                merged["base_url"] = pdefaults["base_url"]
                            if not merged["model"] and pdefaults["model"]:
                                merged["model"] = pdefaults["model"]
                            store["profiles"][pname] = merged
                else:
                    # Migrate legacy flat config.json automatically without losing existing DeepSeek key
                    legacy_base = str(saved.get("base_url") or DEFAULT_BASE_URL)
                    legacy_model = str(saved.get("model") or DEFAULT_MODEL)
                    target = _infer_provider(legacy_base, legacy_model)
                    store["activeProvider"] = target
                    for field in ("api_key", "base_url", "model", "proxy_url"):
                        if field in saved and isinstance(saved[field], str):
                            store["profiles"][target][field] = saved[field]
        except Exception as exc:
            LOG.warning("Failed to load config file %s: %s", CONFIG_FILE, exc)
    return store


def _persist_config_store(store: dict[str, Any]) -> None:
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    CONFIG_FILE.write_text(json.dumps(store, ensure_ascii=False, indent=2), encoding="utf-8")


def load_config() -> dict[str, Any]:
    store = load_config_store()
    active = store["activeProvider"]
    prof = dict(store["profiles"].get(active) or PROVIDER_DEFAULTS["deepseek"])
    if not prof.get("base_url"):
        prof["base_url"] = PROVIDER_DEFAULTS.get(active, {}).get("base_url") or DEFAULT_BASE_URL
    if not prof.get("model"):
        prof["model"] = PROVIDER_DEFAULTS.get(active, {}).get("model") or DEFAULT_MODEL
    prof["activeProvider"] = active
    prof["profiles"] = store["profiles"]
    return prof


def save_config(updates: dict[str, Any]) -> dict[str, Any]:
    store = load_config_store()
    action = str(updates.get("action") or "save").strip().lower()

    req_provider = str(updates.get("provider") or "").strip().lower()
    req_model = str(updates.get("model") or "").strip()
    req_base = str(updates.get("base_url") or "").strip()

    if req_provider not in store["profiles"]:
        req_provider = _infer_provider(req_base, req_model) if (req_base or req_model) else store["activeProvider"]

    prof = store["profiles"][req_provider]
    if action == "switch":
        store["activeProvider"] = req_provider
        if req_model:
            prof["model"] = req_model
    else:
        store["activeProvider"] = req_provider
        for key in ("base_url", "model", "proxy_url"):
            if key in updates and isinstance(updates[key], str):
                prof[key] = updates[key].strip()
        if "api_key" in updates and isinstance(updates["api_key"], str):
            new_key = updates["api_key"].strip()
            if new_key and "***" not in new_key:
                prof["api_key"] = new_key
        if not prof.get("base_url") and PROVIDER_DEFAULTS[req_provider]["base_url"]:
            prof["base_url"] = PROVIDER_DEFAULTS[req_provider]["base_url"]
        if not prof.get("model") and PROVIDER_DEFAULTS[req_provider]["model"]:
            prof["model"] = PROVIDER_DEFAULTS[req_provider]["model"]

    _persist_config_store(store)
    return load_config()


def _mask_key(key: str) -> str:
    if not key:
        return ""
    return f"{key[:4]}***{key[-4:]}" if len(key) > 10 else "***"


def public_config(cfg: dict[str, Any]) -> dict[str, Any]:
    key = cfg.get("api_key", "")
    raw_profiles = cfg.get("profiles") or {}
    public_profiles: dict[str, dict[str, Any]] = {}
    for pname in ("deepseek", "gemini", "custom"):
        p = raw_profiles.get(pname) or PROVIDER_DEFAULTS[pname]
        pkey = p.get("api_key", "")
        public_profiles[pname] = {
            "hasApiKey": bool(pkey),
            "apiKeyPreview": _mask_key(pkey),
            "baseUrl": p.get("base_url", PROVIDER_DEFAULTS[pname]["base_url"]),
            "model": p.get("model", PROVIDER_DEFAULTS[pname]["model"]),
            "proxyUrl": p.get("proxy_url", ""),
        }
    return {
        "activeProvider": cfg.get("activeProvider", "deepseek"),
        "hasApiKey": bool(key),
        "apiKeyPreview": _mask_key(key),
        "baseUrl": cfg.get("base_url", DEFAULT_BASE_URL),
        "model": cfg.get("model", DEFAULT_MODEL),
        "proxyUrl": cfg.get("proxy_url", ""),
        "bridgeUrl": bridge_client._base_url(),
        "profiles": public_profiles,
    }


def build_chat_completions_url(base_url: str) -> str:
    """Resolve OpenAI-compatible chat completions endpoint for DeepSeek, Gemini, and custom providers."""
    clean = (base_url or DEFAULT_BASE_URL).strip().rstrip("/")
    if clean.endswith("/chat/completions"):
        return clean
    lower = clean.lower()
    if lower.endswith("/v1") or "/v1/" in lower or "/v1beta" in lower or lower.endswith("/openai"):
        return clean + "/chat/completions"
    return clean + "/v1/chat/completions"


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


async def search_and_unlock_tools(
    query: str,
    unlocked_tools: list[str],
    limit: int = 8,
) -> tuple[bool, str]:
    all_tools = await get_all_openai_tools()
    clamped_limit = max(1, min(int(limit or 8), 15))
    raw_query = (query or "").strip().lower()
    if not raw_query:
        return True, json.dumps(
            {"totalAvailable": len(all_tools), "matchedCount": 0, "unlockedTools": [], "hint": "Provide keywords."},
            ensure_ascii=False,
        )

    terms: list[str] = [t for t in re.split(r"[\s,;/|，、]+", raw_query) if t]
    expanded_terms: list[str] = list(terms)
    for zh, en_list in _ZH_TO_EN_HINTS.items():
        if zh in raw_query:
            expanded_terms.extend(en_list)

    scored: list[tuple[int, str, str]] = []
    for name, schema in all_tools.items():
        name_l = name.lower()
        desc = schema["function"].get("description", "")
        desc_l = desc.lower()
        score = 0
        for term in expanded_terms:
            if term in name_l:
                score += 5
            if term in desc_l:
                score += 2
        if score > 0:
            scored.append((score, name, desc))

    scored.sort(key=lambda item: (-item[0], item[1]))
    top_matches = scored[:clamped_limit]

    newly_unlocked: list[dict[str, str]] = []
    for _, name, desc in top_matches:
        if name not in unlocked_tools:
            unlocked_tools.append(name)
        short_desc = desc.splitlines()[0][:140] if desc else ""
        newly_unlocked.append({"name": name, "description": short_desc})

    result = {
        "query": query,
        "totalAvailable": len(all_tools),
        "matchedCount": len(newly_unlocked),
        "unlockedTools": newly_unlocked,
        "note": "These tools are now unlocked and directly callable in the next round."
        if newly_unlocked
        else "No tools matched this query. Try broader English keywords (e.g. report, simulation, matrix, diagram, validation, teamwork).",
    }
    return True, json.dumps(result, ensure_ascii=False)


async def select_tools_for_prompt(
    user_message: str,
    history: list[dict[str, Any]],
    unlocked_tools: list[str] | None = None,
) -> list[dict[str, Any]]:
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

    for name in unlocked_tools or []:
        if name not in selected_names and name in all_tools:
            selected_names.append(name)

    selected_schemas = [SEARCH_TOOLS_SCHEMA] + [all_tools[n] for n in selected_names if n in all_tools][:48]
    return selected_schemas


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

    session = get_or_create_session(session_id)
    history: list[dict[str, Any]] = session["messages"]
    ui_messages: list[dict[str, Any]] = session["uiMessages"]

    if not ui_messages or session.get("title") in ("", "新对话"):
        clean_title = " ".join(user_text.split())
        session["title"] = (clean_title[:24] + "...") if len(clean_title) > 24 else clean_title

    ui_messages.append({"role": "user", "text": user_text})
    assistant_ui: dict[str, Any] = {
        "role": "assistant",
        "text": "",
        "reasoning": "",
        "tools": [],
        "error": None,
    }
    ui_messages.append(assistant_ui)
    save_session(session)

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

    unlocked_tools: list[str] = session.setdefault("unlockedTools", [])
    endpoint = build_chat_completions_url(cfg["base_url"])

    headers = {
        "Authorization": f"Bearer {api_key}",
        "Content-Type": "application/json",
    }

    try:
        async with _build_deepseek_client(cfg) as http:
            for round_idx in range(MAX_TOOL_ROUNDS):
                tools = await select_tools_for_prompt(user_text, history, unlocked_tools)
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
                        err_msg = f"大模型 API 返回错误 (HTTP {resp.status_code}): {err_body[:600]}"
                        assistant_ui["error"] = err_msg
                        yield _sse("error", {"message": err_msg})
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
                            assistant_ui["reasoning"] += r_delta
                            yield _sse("reasoning", {"delta": r_delta})

                        c_delta = delta.get("content")
                        if c_delta:
                            content_parts.append(c_delta)
                            assistant_ui["text"] += c_delta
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

                        tool_ui_entry = {
                            "id": tc["id"],
                            "name": fn_name,
                            "arguments": parsed_args,
                            "ok": None,
                            "preview": "",
                        }
                        assistant_ui["tools"].append(tool_ui_entry)
                        yield _sse("tool_call", {"id": tc["id"], "name": fn_name, "arguments": parsed_args})
                        if fn_name == "search_tools":
                            ok, result_text = await search_and_unlock_tools(
                                str(parsed_args.get("query") or ""),
                                unlocked_tools,
                                int(parsed_args.get("limit") or 8),
                            )
                        else:
                            ok, result_text = await execute_mcp_tool(fn_name, parsed_args)
                        preview = result_text[:400] + ("..." if len(result_text) > 400 else "")
                        tool_ui_entry["ok"] = ok
                        tool_ui_entry["preview"] = preview
                        yield _sse("tool_result", {"id": tc["id"], "name": fn_name, "ok": ok, "preview": preview})

                        history.append(
                            {
                                "role": "tool",
                                "tool_call_id": tc["id"],
                                "content": result_text,
                            }
                        )
                    save_session(session)
                    # Continue loop so DeepSeek can inspect tool results and respond
                    continue

                # Final answer without further tool calls
                assistant_msg["content"] = assistant_msg["content"] or ""
                history.append(assistant_msg)
                save_session(session)
                yield _sse("done", {"rounds": round_idx + 1, "sessionId": session["sessionId"], "title": session["title"]})
                return

            err_msg = f"已达到单轮最大工具调用次数 ({MAX_TOOL_ROUNDS})，请拆分为更小的指令继续。"
            assistant_ui["error"] = err_msg
            yield _sse("error", {"message": err_msg})
    except httpx.ConnectError as exc:
        err_msg = f"无法连接大模型服务 ({cfg['base_url']}): {exc}"
        assistant_ui["error"] = err_msg
        yield _sse("error", {"message": err_msg})
    except Exception as exc:
        LOG.error("Chat stream failed:\n%s", traceback.format_exc())
        err_msg = f"对话处理异常: {exc}"
        assistant_ui["error"] = err_msg
        yield _sse("error", {"message": err_msg})
    finally:
        save_session(session)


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
    SESSION_CACHE.pop(_safe_session_id(session_id), None)
    return JSONResponse({"ok": True, "sessionId": _safe_session_id(session_id)})


async def api_list_sessions(request: Request) -> JSONResponse:
    return JSONResponse({"sessions": list_saved_sessions()})


async def api_get_session(request: Request) -> JSONResponse:
    session_id = request.path_params["session_id"]
    record = load_session(session_id)
    if record is None:
        return JSONResponse({"found": False, "sessionId": _safe_session_id(session_id), "uiMessages": []})
    return JSONResponse(
        {
            "found": True,
            "sessionId": record["sessionId"],
            "title": record.get("title", "新对话"),
            "updatedAt": record.get("updatedAt"),
            "uiMessages": record.get("uiMessages", []),
        }
    )


async def api_delete_session(request: Request) -> JSONResponse:
    session_id = request.path_params["session_id"]
    deleted = delete_session(session_id)
    return JSONResponse({"ok": True, "deleted": deleted, "sessionId": _safe_session_id(session_id)})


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
        Route("/api/sessions", api_list_sessions, methods=["GET"]),
        Route("/api/sessions/{session_id}", api_get_session, methods=["GET"]),
        Route("/api/sessions/{session_id}", api_delete_session, methods=["DELETE"]),
    ],
)


def main() -> None:
    port = int(os.environ.get("MAGIC_AI_UI_PORT", "18742"))
    LOG.info("Starting Magic AI Modeling Web Backend on http://127.0.0.1:%d (bridge: %s)", port, bridge_client._base_url())
    uvicorn.run(app, host="127.0.0.1", port=port, log_level="info")


if __name__ == "__main__":
    main()

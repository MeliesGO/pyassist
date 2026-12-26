# mimo_llm.py —— 兼容壳：实现已迁至 pyext.openai_llm（OpenAI 兼容统一引擎，MiMo 云端为其缺省端点）。
# 本模块仅做转发，旧脚本 from pyext import mimo_llm 不炸；新代码请直接用 pyext.openai_llm。
from .openai_llm import (  # noqa: F401
    parse_intent, build_messages, build_result, extract_partial_response_text,
    chat_url, resolve_api_key, auth_headers,
    _extract_json, _fallback, _record_usage, _repair_json,
)
from . import mimo_tts as _mimo_tts

MIMO_API_URL = _mimo_tts.MIMO_API_URL  # 旧代码可能引用
_MODEL = "mimo-v2.5"

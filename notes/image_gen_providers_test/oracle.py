#!/usr/bin/env python3
"""Image-gen providers oracle — asal Python vs Kotlin (CASE lines).

Asal modules seedha import hote hain (repo `sys.path` par):
- `agent.image_gen_provider` (contract helpers)
- `plugins.image_gen._common` (shared helpers)
- `plugins.image_gen.openai` / `meta-ai` / `deepinfra` / `xai` /
  `openai-codex` / `krea` / `openrouter` (provider logic)
- `tools.image_generation_tool` + `tools.image_generation_catalog` (FAL)

Network wale hisse monkeypatch se band hain (live catalogs, config file);
pure functions asal code se chalte hain. Output: `CASE|name|json` lines.
"""
import base64
import importlib
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "../../../sources/hermes/repo"))
sys.path.insert(0, REPO)
os.environ.setdefault("FAL_KEY", "test-fal-key")
os.environ.setdefault("PYTHONDONTWRITEBYTECODE", "1")


def case(name, value):
    print("CASE|%s|%s" % (name, json.dumps(value, ensure_ascii=False, sort_keys=True, default=str)))


def jdefault(o):
    if isinstance(o, set):
        return sorted(o)
    return str(o)


import agent.image_gen_provider as igp
import plugins.image_gen._common as common

# --- contract helpers -------------------------------------------------------
for inp, want in [
    ("landscape", "landscape"), ("square", "square"), ("portrait", "portrait"),
    ("bogus", "landscape"), ("", "landscape"), (None, "landscape"),
    ("LANDSCAPE", "landscape"), ("  square  ", "square"),
]:
    case("aspect:%r" % (inp,), {"in": inp, "out": igp.resolve_aspect_ratio(inp)})

for inp in ["landscape", "square", "portrait", "bogus", ""]:
    case("size_for:%s" % inp, {"in": inp, "out": common.size_for(inp)})

for inp in [" a , ,b ", ["a", " ", "b", "", 3, None], "single", [], None, 42]:
    case("norm_refs:%r" % (inp,), {"in": inp, "out": igp.normalize_reference_images(inp)})

# --- resolve_static_model ---------------------------------------------------
MODELS = {
    "m1": {"display": "M1", "quality": "low"},
    "m2": {"display": "M2", "quality": "high"},
}
CFG = {"prov": {"model": "m2"}, "model": "m1"}
for tag, kw in [
    ("explicit", dict(explicit="m2")),
    ("env", dict(env_var="X", config=CFG)),
    ("scoped", dict(config=CFG)),
    ("toplevel", dict(config={"model": "m2"})),
    ("default", dict(config={})),
    ("passthrough", dict(env_var="X", config={"prov": {"model": "custom-9"}}, passthrough=True)),
    ("passthrough_env", dict(env_var="X", config={}, passthrough=True)),
    ("unknown_explicit", dict(explicit="nope", config=CFG)),
]:
    env = {"X": "m1"} if tag in ("env",) else {"X": "custom-9"} if tag == "passthrough_env" else {}
    old = {k: os.environ.get(k) for k in env}
    os.environ.update(env)
    try:
        mid, meta = common.resolve_static_model(
            MODELS, "m1", env_var=kw.pop("env_var", "X"), config_key="prov", **kw)
    finally:
        for k, v in old.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
    case("resolve_static:%s" % tag, {"id": mid, "meta": meta})

# --- collect_source_images / catalog_rows -----------------------------------
case("collect:basic", {"out": common.collect_source_images(
    "http://x/y.png", [" a ", "", "b"], limit=None)})
case("collect:limit", {"out": common.collect_source_images(
    "http://x/y.png", ["a", "b", "c"], limit=2)})
case("collect:none", {"out": common.collect_source_images(None, None)})

ROWS_MODELS = {
    "a": {"display": "A", "speed": "~1s", "strengths": "fast", "price": "$1"},
    "b": {"speed": "~2s"},
}
case("catalog_rows:default", {"out": common.catalog_rows(ROWS_MODELS)})
case("catalog_rows:price", {"out": common.catalog_rows(ROWS_MODELS, price="varies")})

# --- success / error response ----------------------------------------------
case("success_resp", {"out": igp.success_response(
    image="p.png", model="m", prompt="hi", aspect_ratio="square",
    provider="openai", modality="text", extra={"size": "1024x1024", "model": "ignored"})})
case("error_resp", {"out": igp.error_response(
    error="boom", error_type="api_error", provider="xai", model="m",
    prompt="hi", aspect_ratio="portrait")})

# --- OpenAI catalog ---------------------------------------------------------
openai_mod = importlib.import_module("plugins.image_gen.openai")
case("openai:catalog_ids", {"ids": sorted(openai_mod.MODELS.keys())})
case("openai:tiers", {"tiers": {
    k: {"api_model": v.get("api_model"), "quality": v.get("quality")}
    for k, v in openai_mod.MODELS.items()
    if k in ("gpt-image-2-low", "gpt-image-2-medium", "gpt-image-2-high")}})
case("openai:flare", {"entry": openai_mod.MODELS.get("gpt-image-2.5-flare-low")})
case("openai:sunburst_auto", {"entry": openai_mod.MODELS.get("gpt-image-2.5-sunburst")})

# --- Meta-AI catalog --------------------------------------------------------
meta_mod = importlib.import_module("plugins.image_gen.meta-ai")
case("meta:models", {"ids": sorted(meta_mod._MODELS.keys())})
case("meta:default", {"default": meta_mod.DEFAULT_MODEL, "base": meta_mod.DEFAULT_BASE_URL})
case("meta:key_envs", {"envs": list(meta_mod.API_KEY_ENVS)})

# --- DeepInfra --------------------------------------------------------------
di_mod = importlib.import_module("plugins.image_gen.deepinfra")
case("di:row_full", {"out": di_mod._format_catalog_row({
    "id": "black-forest-labs/FLUX.1-dev",
    "metadata": {"description": "d", "pricing": {"per_image_unit": 0.025},
                 "default_width": 1024, "default_height": 1024}})})
case("di:row_bare", {"out": di_mod._format_catalog_row({"id": "x/y", "metadata": {}})})
case("di:row_nometa", {"out": di_mod._format_catalog_row({"id": "x/y"})})
for tag, cat, cfg in [
    ("env", [{"id": "a/b"}], {"model": "c/d"}),
    ("cfg", [{"id": "a/b"}], {"model": "c/d"}),
    ("first", [{"id": "a/b"}, {"id": "e/f"}], {}),
    ("none", [], {}),
]:
    os.environ["DEEPINFRA_IMAGE_MODEL"] = "env-model" if tag == "env" else ""
    try:
        out = di_mod._resolve_model(cat, cfg)
    finally:
        os.environ.pop("DEEPINFRA_IMAGE_MODEL", None)
    case("di:resolve:%s" % tag, {"out": out})

# --- xAI --------------------------------------------------------------------
xai_mod = importlib.import_module("plugins.image_gen.xai")
case("xai:aspects", {"map": xai_mod._XAI_ASPECT_RATIOS})
case("xai:models", {"ids": sorted(xai_mod._MODELS.keys())})
LIVE = {
    "grok-imagine-image": {"input_modalities": ["text", "image"], "aliases": []},
    "grok-imagine-image-9": {"input_modalities": ["text"], "aliases": ["g9"]},
}
orig_live = xai_mod._live_models
xai_mod._live_models = lambda: LIVE
try:
    cat = xai_mod._catalog()
finally:
    xai_mod._live_models = orig_live
case("xai:catalog_merged", {"out": {
    k: {"display": v.get("display"), "modalities": v.get("input_modalities")}
    for k, v in cat.items()}})
orig_cfg = xai_mod.load_image_gen_config
xai_mod.load_image_gen_config = lambda sub=None: {"resolution": "2k"} if sub == "xai" else {}
try:
    res = xai_mod._resolve_resolution()
finally:
    xai_mod.load_image_gen_config = orig_cfg
case("xai:resolution_2k", {"out": res})
orig_cfg = xai_mod.load_image_gen_config
xai_mod.load_image_gen_config = lambda sub=None: {"resolution": "4k"} if sub == "xai" else {}
try:
    res = xai_mod._resolve_resolution()
finally:
    xai_mod.load_image_gen_config = orig_cfg
case("xai:resolution_bad", {"out": res})

# --- Codex ------------------------------------------------------------------
codex_mod = importlib.import_module("plugins.image_gen.openai-codex")
path, body = codex_mod._build_image_request(
    prompt="hi", size="1024x1024", quality="medium", input_images=None)
case("codex:build_text", {"path": path, "body": body})
path, body = codex_mod._build_image_request(
    prompt="hi", size="1024x1536", quality="high",
    input_images=[{"image_url": "data:image/png;base64,AAA"}])
case("codex:build_edit", {"path": path, "body": body})
err_body = json.dumps({"error": {"message": "nope " * 200}})
case("codex:err_json", {"out": codex_mod._summarize_error_body(err_body)})
case("codex:err_raw", {"out": codex_mod._summarize_error_body("plain " * 200)})
case("codex:err_empty", {"out": codex_mod._summarize_error_body("")})
# PNG IHDR 2x3
png = b"\x89PNG\r\n\x1a\n" + b"\x00\x00\x00\x0dIHDR" + (2).to_bytes(4, "big") + (3).to_bytes(4, "big") + b"\x08\x02\x00\x00\x00" + b"\x00" * 10
case("codex:png_size", {"out": codex_mod._png_pixel_size(png)})
case("codex:png_not", {"out": codex_mod._png_pixel_size(b"not a png at all........")})

# --- Krea -------------------------------------------------------------------
krea_mod = importlib.import_module("plugins.image_gen.krea")
payload = krea_mod._build_payload(
    "a cat", "16:9", "medium",
    [{"url": "http://x/i.png", "strength": 0.6}],
    {"seed": 7, "intensity": 50, "complexity": -101, "movement": 200,
     "styles": ["s1"], "moodboards": ["m1", "m2"]})
case("krea:payload_full", {"out": payload})
case("krea:payload_plain", {"out": krea_mod._build_payload("hi", "1:1", "raw", [], {})})
for tag, val, cfg in [
    ("kwarg", "high", None), ("cfg", None, "low"), ("bad", "wild", None), ("none", None, None),
]:
    orig = krea_mod._krea_section
    krea_mod._krea_section = lambda: ({"creativity": cfg} if cfg else {})
    try:
        out = krea_mod._resolve_creativity(val)
    finally:
        krea_mod._krea_section = orig
    case("krea:creativity:%s" % tag, {"out": out})
case("krea:collect_refs", {"out": krea_mod._collect_style_refs(
    "http://x/a.png", ["b", "http://x/a.png", "c"], ["d", {"url": "http://x/e.png"}])})
case("krea:extract_url_list", {"out": krea_mod._extract_result_url(
    {"result": {"urls": ["", "http://x/r.png"], "url": "http://x/fallback.png"}})})
case("krea:extract_url_single", {"out": krea_mod._extract_result_url(
    {"result": {"url": "http://x/only.png"}})})
case("krea:extract_url_none", {"out": krea_mod._extract_result_url({"result": {}})})
for tag, job in [
    ("completed", {"status": "completed"}),
    ("failed", {"status": "failed"}),
    ("pending", {"status": "processing"}),
    ("completed_at", {"status": "weird", "completed_at": "2026-01-01"}),
    ("none", None),
]:
    case("krea:terminal:%s" % tag, {"out": krea_mod._is_terminal(job)})
for kind, detail in [("http", 500), ("timeout", "x"), ("invalid_json", "y"), ("deadline", "processing")]:
    et, msg = krea_mod._POLL_FAILURES[kind]
    case("krea:pollfail:%s" % kind, {"type": et, "msg": msg("job-1", detail)})

# --- OpenRouter -------------------------------------------------------------
or_mod = importlib.import_module("plugins.image_gen.openrouter")
case("or:known_meta", {"meta": or_mod._KNOWN_MODEL_META})
case("or:image_api_ids", {"ids": sorted(or_mod._IMAGE_API_MODELS.keys())})
case("or:aspect_prefs", {"prefs": or_mod._ASPECT_PREFERENCES})
for tag, model, forced in [
    ("known", "google/gemini-3.1-flash-image", None),
    ("forced_ok", "openai/gpt-image-2", "4:3"),
    ("forced_bad", "openai/gpt-image-2", "9:99"),
    ("unknown_model", "someone/unknown-1", None),
    ("unknown_forced_ok", "someone/unknown-1", "16:9"),
]:
    notes = []
    meta = or_mod._image_api_model_meta(model)
    out = or_mod._pick_exact_aspect_ratio("landscape", meta, forced, notes)
    case("or:pick_ratio:%s" % tag, {"out": out, "notes": notes})
or_mod._load_image_gen_config = lambda sub=None: {}
payload, notes = or_mod._build_image_api_payload(
    model_id="openai/gpt-image-2", prompt="hi", semantic_aspect="landscape",
    references=["http://x/a.png", "http://x/b.png"], config_key="openrouter",
    kwargs={"quality": "high", "background": "transparent", "seed": 5, "n": 99,
            "aspect_ratio_exact": "21:9", "resolution": "2K"})
case("or:payload_gpt2", {"payload": payload, "notes": notes})
payload, notes = or_mod._build_image_api_payload(
    model_id="google/gemini-3.1-flash-image", prompt="hi", semantic_aspect="portrait",
    references=[], config_key="openrouter", kwargs={})
case("or:payload_gemini", {"payload": payload, "notes": notes})
case("or:extract_images", {"out": or_mod._extract_images({
    "choices": [{"message": {"images": [
        {"image_url": {"url": "http://x/1.png"}},
        {"image_url": {"url": ""}},
        {"image_url": {}},
    ]}}, {"message": {}}]})})
case("or:access_hint_gated", {"out": or_mod._access_error_hint(
    "OpenRouter", "openai/gpt-5.4-image-2", "OPENROUTER_IMAGE_MODEL", 402, "No endpoints found")})
case("or:access_hint_ok", {"out": or_mod._access_error_hint(
    "OpenRouter", "google/gemini-3-pro-image", "OPENROUTER_IMAGE_MODEL", 500, "boom")})
case("or:api_err_zod", {"out": or_mod._extract_image_api_error(
    type("R", (), {"json": lambda self: {"error": {"name": "ZodError", "message": json.dumps([{"path": ["model"], "message": "bad"}])}}})(), "fb")})
case("or:api_err_msg", {"out": or_mod._extract_image_api_error(
    type("R", (), {"json": lambda self: {"error": {"message": "auth failed"}}, "text": "t"})(), "fb")})
case("or:slug", {"out": or_mod._model_slug("openai/gpt-image-2")})
for tag, v in [("int", 3), ("float", 2.7), ("str", " 42 "), ("bool", True), ("bad", "x"), ("none", None)]:
    case("or:coerce:%s" % tag, {"out": or_mod._coerce_int(v)})
# _select_surface with stubbed catalog probe
orig_fetch = or_mod._fetch_image_api_catalog
or_mod._fetch_image_api_catalog = lambda base_url, api_key: frozenset({"someone/new-model"})
try:
    for tag, model in [
        ("chat_only", or_mod.DEFAULT_MODEL),
        ("curated", "openai/gpt-image-2"),
        ("live", "someone/new-model"),
        ("unknown", "someone/else"),
    ]:
        out = or_mod._select_surface(model, "https://openrouter.ai/api/v1", "k", "openrouter")
        case("or:surface:%s" % tag, {"out": out})
finally:
    or_mod._fetch_image_api_catalog = orig_fetch

# --- FAL --------------------------------------------------------------------
import tools.image_generation_catalog as falcat
import tools.image_generation_tool as faltool

case("fal:catalog_count", {"count": len(falcat.FAL_MODELS), "default": falcat.DEFAULT_MODEL})


def fal_entry(e):
    return {
        "display": e["display"], "speed": e["speed"], "strengths": e["strengths"],
        "price": e["price"], "size_style": e["size_style"], "sizes": e["sizes"],
        "defaults": e["defaults"], "supports": sorted(e["supports"]),
        "edit_endpoint": e.get("edit_endpoint"),
        "edit_supports": sorted(e["edit_supports"]) if e.get("edit_supports") else None,
        "max_reference_images": e.get("max_reference_images"),
        "edit_image_param": e.get("edit_image_param"),
    }


case("fal:catalog_all", {"models": {k: fal_entry(v) for k, v in falcat.FAL_MODELS.items()}})
case("fal:upscaler", {"model": falcat.UPSCALER_MODEL, "factor": falcat.UPSCALER_FACTOR,
                      "creativity": falcat.UPSCALER_CREATIVITY, "resemblance": falcat.UPSCALER_RESEMBLANCE,
                      "guidance": falcat.UPSCALER_GUIDANCE_SCALE, "steps": falcat.UPSCALER_NUM_INFERENCE_STEPS})
for tag, mid, prompt, ar, seed, ov, imgs in [
    ("flux_text", "fal-ai/flux-2/klein/9b", "a cat", "landscape", None, {}, None),
    ("flux_seed", "fal-ai/flux-2/klein/9b", "a cat", "square", 42, {"num_inference_steps": 8, "bogus": 1}, None),
    ("flux_edit", "fal-ai/flux-2/klein/9b", "edit it", "portrait", None, {}, ["http://x/a.png", "http://x/b.png"]),
    ("banana_text", "fal-ai/nano-banana-pro", "hi", "portrait", None, {}, None),
    ("gpt2_text", "fal-ai/gpt-image-2", "hi", "landscape", None, {}, None),
    ("gpt2_edit", "fal-ai/gpt-image-2", "hi", "landscape", None, {}, ["http://x/a.png"]),
    ("seedream", "bytedance/seedream/v5/pro/text-to-image", "hi", "square", None, {}, None),
    ("kling_edit", "fal-ai/kling-image/v3/text-to-image", "hi", "square", None, {}, ["http://x/a.png", "http://x/b.png"]),
    ("krea_fal", "fal-ai/krea/v2/medium/text-to-image", "hi", "square", None, {}, None),
]:
    out = faltool._build_payload(mid, prompt, ar, seed, ov, image_urls=imgs)
    case("fal:payload:%s" % tag, {"out": out})
for tag, mid, prompt, ar, seed, ov, srcs in [
    ("ok_text", "fal-ai/flux-2/klein/9b", "hi", "landscape", None, {}, []),
    ("ok_edit", "fal-ai/flux-2/klein/9b", "hi", "landscape", None, {}, ["http://x/a.png"] * 12),
    ("no_edit_model", "fal-ai/z-image/turbo", "hi", "landscape", None, {}, ["http://x/a.png"]),
    ("bad_aspect", "fal-ai/flux-2/klein/9b", "hi", "weird", None, {}, []),
    ("blank_prompt", "fal-ai/flux-2/klein/9b", "  ", "landscape", None, {}, []),
]:
    try:
        meta = falcat.FAL_MODELS[mid]
        ep, args = faltool._prepare_fal_request(mid, meta, prompt, ar, seed, ov, srcs)
        case("fal:prepare:%s" % tag, {"endpoint": ep, "args": args})
    except Exception as exc:
        case("fal:prepare:%s" % tag, {"error": str(exc)})
for tag, mid in [("known", "fal-ai/flux-2-pro"), ("unknown", "nope/model")]:
    orig_read = faltool._read_image_gen_key
    faltool._read_image_gen_key = lambda k, _m=mid: _m if k == "model" else None
    try:
        mid_out, meta = faltool._resolve_fal_model()
    finally:
        faltool._read_image_gen_key = orig_read
    case("fal:resolve:%s" % tag, {"id": mid_out})

# --- sniff (agent.image_routing) --------------------------------------------
try:
    from agent.image_routing import _sniff_mime_from_bytes
    png_b = b"\x89PNG\r\n\x1a\n" + b"\x00" * 20
    jpg_b = b"\xff\xd8\xff\xe0" + b"\x00" * 20
    gif_b = b"GIF89a" + b"\x00" * 20
    webp_b = b"RIFF\x00\x00\x00\x00WEBPVP8 " + b"\x00" * 10
    for tag, raw in [("png", png_b), ("jpg", jpg_b), ("gif", gif_b), ("webp", webp_b), ("junk", b"hello world........")]:
        case("sniff:%s" % tag, {"out": _sniff_mime_from_bytes(raw)})
except Exception as exc:
    case("sniff:unavailable", {"error": "%s: %s" % (type(exc).__name__, exc)})

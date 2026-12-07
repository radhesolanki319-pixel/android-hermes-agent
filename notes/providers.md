# Note: providers/ + plugins/model-providers/ — Model wali companies se baat

*Phase 3 gehri padhai. Daave padhi gayi files se hain. Ek suraksha-wali
baat §2 ke ⭐ me hai — key ki value kahi nahi likhi gayi hai.*

## 1. Kaam (aasan shabdon me)

Har model-company (OpenAI, Anthropic, Gemini, OpenRouter, FreeLLMAPI,
ya apna custom endpoint) ka ek saaf "profile" — uska address (base_url),
key kis env se aayegi, kaun se model milte hain, aur uski khaasiyat
(reasoning ka andaaz aadi). Agent ko company badalne par apna code
nahi badalna padta: woh sirf profile padhta hai aur usi hisaab se
client banata hai. **User ke pakke niyam (provider/model/key kabhi
reset nahi) ki neev yahi design hai.**

## 2. Bade files aur unka role

| File | Role |
|---|---|
| `providers/base.py` (435 lines) | `ProviderProfile` dataclass (line 42) — profile ka saaf contract. Profile **sirf bayan karta hai, client nahi banata** (Phase 1 se pakka; ab methods bhi dekhe): `fetch_models()`, `prepare_messages()`, `build_extra_body()`, `build_api_kwargs_extras()`, `default_reasoning_config()`, `supported_reasoning_efforts()`, `get_model_context_length()`, `get_max_tokens()`, `create_client()` (default None — asal client agent banata hai), `resolve_aux_model()` (sahayak kaam ke liye chhota model). |
| `providers/__init__.py` (707 lines) | Registry + khoj (discovery). `_REGISTRY` dict (line 55); `register_provider()` (line 122); `get_provider_profile()` (line 192) pehli baar me lazy discovery chalata hai. Khoj ke teen srot: repo ke `plugins/model-providers/`, user ke home ke plugins, aur installed plugins (`_discover_*` functions) — plugin.yaml me `kind: model-provider` likha ho toh hi uthata hai (`_declares_model_provider_kind`). Alias ka bhi hisaab hai (ek company, kai naam). |
| `plugins/model-providers/<naam>/` (40+ folders) | Har company ka asal profile: `plugin.yaml` (naam, kind, version, author) + `__init__.py` (profile class + `register_provider(...)` ki call). List: anthropic, gemini, openrouter, deepseek, groq, kimi-coding, ollama-cloud, lmstudio, nous, **custom**, **freellmapi** aadi (ls saboot). |
| `plugins/model-providers/custom/__init__.py` (105 lines) | `CustomProfile` — **phone ki config asal me yahi istemal karti hai** (Phase 1). base_url user-configured; koi fixed key nahi (`env_vars=()`); host dekh kar khaasiyat (Mistral/Groq/Ollama ke liye reasoning-effort ke chhote badlav). `fetch_models` tabhi jata hai jab base_url set ho. |
| `plugins/model-providers/freellmapi/__init__.py` (82 lines) | ⭐ **User ka apna plugin** (plugin.yaml: author "Radhe Solanki (Boss)", version 1.0.0). `FreeLLMProfile`: default base_url `https://freellmapi-backup.onrender.com/v1`; 15 flagship models ki fallback list (`auto`, `gemini-3.8-flash`, `qwen-3.8-27b`, `claude-haiku-4.5` aadi); `fetch_models` pehle server se list maangta hai, na mile toh fallback list deta hai; reasoning effort ko `reasoning_effort` top-level me badalta hai; aliases: `freeapi`, `freellm`, `omniroute`, `flagship`, `boss-router`. |

⭐ **Suraksha-wali khoj (bina value likhe):** freellmapi plugin me ek
**hardcoded fallback API key code ke andar** rakhi hai
(`FREELLM_DEFAULT_API_KEY`, file ke upar ke hisse me). `fetch_models`
ki key ki kataar: di gayi key → `FREELLM_API_KEY` env → `UNIFIED_API_KEY`
env → **yeh baked key**. Matlab env khali ho toh app chupchaap baked
key se chalti rahegi. (Purana project niyam bhi yahi tha: baked key
sirf khali jagah bhare, user ki saved key hamesha jeete — par key ka
**code me hona** apne aap me ek jokhim hai: jiske paas code, uske
paas key.) Kotlin rebuild ke liye iska faisla §5 me hai.

## 3. Input / Output / Side-effects

**Input:** provider ka naam (config se / request se), model ka naam,
env me keys (`FREELLM_API_KEY`, `UNIFIED_API_KEY`, har company ke
apne env naam profile ke `env_vars` me), config ke `providers:` hisse
se custom endpoints.

**Output:** `ProviderProfile` object — agent usse base_url, tayyaar
kiye hue messages, extra body/kwargs, reasoning config, model ki
context-length aur model list leta hai. `fetch_models()` network par
`/models` maang kar taaza list deta hai (timeout 8s default).

**Side-effects:**
- Discovery ke samay saare plugin folders ke `__init__.py` **import**
  hote hain (har ek apna `register_provider` chalata hai) — matlab
  plugin ka code chalta hai; isiliye plugins par bharosa zaroori hai.
- Home ke plugins badle toh registry khud refresh hoti hai
  (`_refresh_home_layer` — stamp jaanch par).
- Network: sirf `fetch_models`/usage jaanch par; aam chat ka call
  agent khud karta hai, profile nahi.

## 4. Dusre modules se rishta

- **agent/**: profile padh kar OpenAI/Anthropic client banata hai;
  `api_mode` aur transport ka faisla wahi hota hai.
- **hermes_cli/**: setup/auth commands (`hermes model`, login) isi
  registry ko istemal karte hain; `hermes_cli.auth.PROVIDER_REGISTRY`
  se iska mel bhi rakha jata hai (`provider_source()` comment saboot).
- **gateway/**: `_resolve_runtime_agent_kwargs()` (gateway/run.py)
  config se provider/model nikaal kar agent ko deta hai — galat
  provider par typed error (gateway note §4).
- **plugins/ (aam system)**: model-provider ek plugin kind hai;
  loader ka aam dhancha plugins note/Phase 1 §11 me hai.

## 5. Android/Kotlin me dobara banane ki khaas baatein

- **Seedha ban jayega:** Profile ka contract chhota aur saaf hai —
  Kotlin me ek `ProviderProfile` interface + har company ki ek
  data-class entry. Pehle sirf teen chahiye: **custom**
  (OpenAI-compatible), **freellmapi**, aur chaaho toh openrouter.
  40 providers ka bojh NAHI uthega.
- **⭐ Key ka faisla (sabse zaroori):** Kotlin rebuild me **koi
  baked/hardcoded key nahi hogi**. Key sirf Android Keystore /
  EncryptedSharedPreferences se aayegi; user ne jo provider/model/
  key rakhi hai wahi chalegi, kabhi reset nahi (user ka pakka
  niyam). Baked key wala purana tareeka yahi dafan hoga — yeh is
  module ki sabse badi sudhaar-wali baat hai.
- **Mushkil hai:** `fetch_models` ki fallback-soch (server se list,
  na mile toh rakhi hui list) aur reasoning-effort ke har company ke
  alag andaaz — Kotlin me yeh profile ke chhote-chhote override se
  hoga; FreeLLMAPI ke liye `reasoning_effort` top-level bhejna
  hu-ba-hu rakhna hoga warna model ka vyavhaar badlega.
- **Badalna padega:** Discovery (folder scan + import) ki jagah
  Kotlin me band registry (compile-time list) — phone par bahari
  plugin code chalana suraksha ke liye bhi galat hai aur zaroori
  bhi nahi. Naya provider jodna ho toh app update se aayega.

## 6. Khule sawal / jo saaf nahi hua

1. Profile ke `prepare_messages` / `build_extra_body` ke asal
   override kin-kin providers me **asal me** alag hain — sirf custom
   aur freellmapi gehrai se padhe; baaki 38 ka saransh nahi banaya
   (phone ke liye zaroori bhi nahi samjha).
2. Config me user ke custom provider (naam wala, jaise
   `providers.<naam>` entries) ka profile registry se kaise bandhta
   hai — `_has_named_custom_provider` dekha, poora rasta nahi padha.
   Phone ki config `custom` istemal karti hai, isliye yeh Phase 4
   se pehle pakka karna hoga.
3. Baked key asal me **kaun si** hai aur abhi bhi chalti hai ya nahi —
   jaan-bujh kar jaanch nahi ki (value padhna is kaam ka hissa nahi
   tha); faisla sirf itna hai: naye roop me aisi key nahi hogi.

# Note: tools/ — Auzaar (haath-pair) + tools/android_tools.py

*Phase 3 gehri padhai. Daave padhi/grep ki gayi files se hain.
Ek sudhaar Phase 1 ke nakse par §2 ke ⭐ me hai.*

## 1. Kaam (aasan shabdon me)

Agent ke haath-pair yahi hain: file padhna-likhna, terminal chalana,
web khojna, photo samajhna, phone ke kaam karna — har kaam ek "tool"
hai. Model sirf naam lekar bulata hai; asal chalana is hisse ka kaam
hai. Teen paratein hain: har tool khud ko ek registry me darj karta
hai, `toolsets.py` batata hai ki kis jagah kaun se auzaar dikhenge,
aur `model_tools.py` sabko ikattha karke model ke saamne rakhta hai
aur bulawa aane par chalata hai.

## 2. Bade files aur unka role

| File | Role |
|---|---|
| `tools/registry.py` (1,044 lines) | **Dil.** `ToolRegistry` class: `register()` (line 667) — har tool apna naam, toolset, JSON schema, handler function aur `check_fn` (yeh tool is machine par chalega ya nahi, jaise "Android hai?") darj karta hai. `get_definitions()` (line 844) model ko dene wali list banata hai; `dispatch()` (line 894) naam se handler chalata hai. Khoj (discovery) AST padh kar hoti hai — kaun si file register karti hai, bina use chalaye pehchanta hai (`discover_builtin_tools`, line 97). `check_fn` ke nateeje 30s TTL cache me rehte hain. |
| `model_tools.py` (root, 993 lines) | Ikattha karne wala: saari `tools/*.py` files ko import karna hi discovery hai (import = register). `get_tool_definitions(enabled_toolsets, disabled_toolsets)` (line 215) toolset ke hisaab se chhaant kar model-layak schemas deta hai; `handle_function_call()` (line 873) bulawa lekar `registry.dispatch()` ko deta hai. |
| `toolsets.py` (root, 508 lines) | Samooho ki soochi: `TOOLSETS` dict (line 78) — har platform/jagah ke liye kaun se tools (jaise `messaging`, `api_server`, `android`...)। `resolve_toolset()` includes ki jaali kholti hai; plugin toolsets bhi yahi ghulte hain. |
| `tools/android_tools.py` (1,104 lines) | ⭐ **User ke apne phone auzaar.** Neeche vistaar. |
| `tools/environments/` (18 files) | Terminal ke peeche ke maahaul: `local.py` (usi machine par), `docker.py`, `ssh.py`, `modal.py`, `daytona.py`, `singularity.py`, `vercel_sandbox.py` — ek sajha base (`base.py`) par. Phone ke liye sirf "local" wala khayal kaam ka hai. |
| `tools/skill_manager_tool.py` + `skill_*.py` bhai | Skills ko padhna-likhna-badalna — skills note me vistaar. |
| `tools/memory_tool.py` + `memory_tool_store.py` | `memory` naam ka tool (line 449 par register) — memory note me. |
| `tools/approval*.py` (kai files) | Khatarnak command se pehle anumati: `approval.py`, `approval_gateway_wait.py`, `approval_smart.py`, `approval_yolo.py` aadi — gateway ke SSE approval se judta hai. |
| Baaki ~270 files | Browser (kai `browser_*.py`), web search, vision, audio, file, terminal aadi ke asal handler — har ek apni file, apna register. |

⭐ **Sudhaar (Phase 1 ke "6 Android tools" par):** `android_tools.py`
me asal me **7 tools** darj hain — torch, battery, clipboard, vibrate,
camera, media, **aur display** (`android_display`, file ke dusre
aadhe hisse me). Display wala ek khaas `screen-boost` script par
nirbhar hai jo **Termux ka poora path hardcode** karti hai
(`/data/data/com.termux/files/usr/bin/screen-boost`) — matlab woh
sirf user ke phone ki khaas taiyaari par chalta hai, aam Android par
nahi.

## 3. Input / Output / Side-effects

**Ek tool ka jeevan:**
1. Model tool-call deta hai: naam + JSON args.
2. `handle_function_call()` → `registry.dispatch(name, args)` →
   sahi handler chalta hai.
3. Handler **hamesha ek string** (aksar JSON band ki hui) lautata
   hai — wohi model ko "tool result" ban kar jati hai.

**Android tools ka andar ka sach** (android_tools.py khud padha):
- Har tool pehle `shutil.which("termux-...")` se jaanchta hai ki
  Termux-API ki command hai ya nahi; na ho toh JSON error lautata
  hai (crash kabhi nahi).
- Asal kaam `subprocess.run([...])` se: `termux-torch on/off`,
  `termux-battery-status`, `termux-clipboard-get/set`,
  `termux-vibrate -d <ms>`, `termux-camera-photo -c <id> <path>`,
  `termux-media-player play`, `termux-open-url`, aur YouTube ke
  liye `yt-dlp` (90s timeout). Har command ka timeout 5-15s.
- Battery me ek doosra rasta bhi hai: Termux command na mile toh
  `hermes_platform.termux_adapter.get_battery_status()` se
  `/sys/class/power_supply` padhta hai.
- `check_fn=_check_android_available` — Android/Termux na ho toh
  yeh tools model ko **dikhte hi nahi**.
- Side-effects seedhe hain: phone ki asal haalat badalti hai
  (torch jalta hai, photo banti hai, clipboard badalta hai) — koi
  chhupa hisaab nahi.

**Registry ke side-effects:** discovery par files import hoti hain
(code chalta hai); check_fn cache process-bhar rehta hai.

## 4. Dusre modules se rishta

- **agent/**: loop `model_tools` ke dono darwaze istemal karta hai
  (definitions lena, call chalana) — agent note §4.
- **hermes_platform/**: android tools `is_android()` aur
  termux_adapter par tike hain (machine ki pehchan).
- **gateway/**: platform ke hisaab se toolset chuna jata hai
  (`_get_platform_tools(user_config, "api_server")` — gateway note);
  approval ka rasta gateway ke stream tak jata hai.
- **skills/**: skill wale tools yahi ke registry me darj hote hain;
  skill padhna bhi ek tool hai (`skill_view`).

## 5. Android/Kotlin me dobara banane ki khaas baatein

- **Seedha ban jayega:** Registry ka khayal (naam + schema + handler
  + uplabdhata-jaanch) Kotlin me ek saaf interface se utrega —
  asal me aur behtar: compile-time suraksha ke saath. Toolset wala
  chhaant-ne ka dhancha bhi waisa ka waisa kaam aayega (app ke
  alag-alag hisso me alag auzaar).
- **⭐ Android tools — sabse badi jeet yahi hai:** Python me har
  phone kaam Termux-API ki command par tika hai (command ho toh
  kaam, na ho toh error). Kotlin me yahi 7 kaam **Android ke seedhe
  APIs** se honge: torch → CameraManager, battery → BatteryManager,
  clipboard → ClipboardManager, vibrate → Vibrator, camera →
  CameraX/intent, media → MediaPlayer/ExoPlayer, display → asal
  me yeh wala **nahi banega** (screen-boost wali chaal phone-khaas
  thi; Android aam app ko display calibration badalne nahi deta —
  yeh seema note karna zaroori hai). Nateeja: tez, pakka, bina
  Termux ke — aur yahi is poore project ka vaada hai.
- **Mushkil hai:** (1) Terminal tool — Python me local shell seedha
  milta hai; Android app ke andar asal shell chalana is project ka
  sabse kathin hissa hoga (app ke apne sandbox me seemit shell hi
  mumkin hai — yeh seema Phase 4 ki sabse badi design baat hai).
  (2) Browser wale auzaar (kai files, CDP par tike) — BAAD ME,
  WebView wale roop me.
- **Badalna padega:** Approval ka dhancha — Python me yeh gateway/
  CLI ke intezaar par tika hai; Kotlin me yeh Android ka asal
  dialog/notification hoga, aur "khatarnak command" ki pehchan
  wali soochi (`approval_detection` aadi) niyamo ke roop me utregi.

## 6. Khule sawal / jo saaf nahi hua

1. ~270 tool files me se **kaun se asal me phone par chalte hain**
   (check_fn paas karte hain) — gin kar nahi dekha; Phase 4 ki
   chhaant-soochi ke liye yeh ginati zaroori hogi.
2. Terminal tool ka asal handler (`tools/environments/local.py`
   ke peeche ka tool) gehrai se nahi padha — upar wali "sabse
   kathin" wali baat isiliye ek andaza hai, pakki jaanch nahi.
   **(Andaza — saaf taur par nishan.)**
3. `android_media` ka yt-dlp wala rasta phone par asal me kitna
   chalta hai — code dekha, chala kar nahi dekha (is project me
   kuch chalana mana bhi hai).

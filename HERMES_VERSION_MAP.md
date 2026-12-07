# HERMES_VERSION_MAP — Phase 0: Kaun sa Hermes kaha hai

*Padhai sirf text par hui hai (files padhi gayi hain). Kuch chalaya, khola
(extract) ya install NAHI kiya gaya. Jo baat saboot se nahi mili, woh saaf
"pakka nahi" likhi hai.*

---

## 1. Repo copy — `~/workspace/own-app-lab/sources/hermes/repo/`

- **Aakar:** 242 MB (bina `.git` aur bina `.venv` ke — sirf source).
- **Pehchan:** `pyproject.toml` ke hisaab se package ka naam `hermes-agent`,
  author **Nous Research**, license **MIT**. Version wali line me `0.0.0`
  likha hai — yeh sirf placeholder hai, asal version is file se nahi milta
  (saboot: `repo/pyproject.toml`).
- **Python:** `requires-python = ">=3.11,<3.15"`, par comments saaf kehte
  hain ki asal me sirf **Python 3.14** supported hai
  (saboot: `repo/pyproject.toml`).
- **Upstream jad:** Yeh copy NousResearch ke Hermes Agent par bani hai.
  Andar ke apne dastavej kehte hain: upstream commit
  `cf23a1a5cc3e02b2a2d4526b4a1ac66ffaac614b`, jo `hermes-agent-main.zip`
  se aaya tha — 17,980 files, byte-for-byte milaan ka dawa
  (saboot: `repo/SOURCE_AUDIT.md`, `repo/REENGINEERING_PLAN.md`).
- **Samay ka andaza:** `pyproject.toml` ke comments me v0.20.0 → v0.20.6
  update ka zikr hai (2026-08-29 ko dekha gaya) aur kuch tareekhein
  2026-09-10 tak ki hain. Matlab yeh snapshot **v0.20.6 ke baad ka,
  lagbhag Sep–Oct 2026** ka hai. `REENGINEERING_VERIFICATION.md` ki
  tareekh 2026-10-10 hai.

### Yeh copy saaf-suthri upstream NAHI hai — ismein apni customization hai

README hi badla hua hai: upar "JARVIS — Autonomous Personal AI Assistant"
likha hai, Commander "Boss", runtime "Android (Termux Native) & Linux"
(saboot: `repo/README.md`). Andar ke dastavej
(`repo/REENGINEERING_PLAN.md` — "Current verified status") ke mutabiq
yeh badlav pehle se ho chuke hain:

| Badlav | Saboot (file) |
|---|---|
| Android/Termux pehchan: `is_android()`, `is_termux()`, Termux adapter | `repo/hermes_platform/termux_adapter.py` (khud padha) |
| Zero-daemon guard — phone par background server band | `repo/REENGINEERING_VERIFICATION.md` §4; files: `tools/terminal_tool_guards.py`, `gateway/run.py`, `cron/scheduler_thread.py` (dastavej ke naam) |
| Persona system — naam "JARVIS", user "Boss", Hinglish tone default | `repo/persona_config.py` (khud padha) |
| Gemini 3-only niyam — purane Gemini model apne aap 3-series par | `repo/agent/agent_init.py` line 2406 ke aas-paas (grep se mila) |
| Android hardware tools: torch, battery, clipboard, vibrate, camera, media — Termux-API se | `repo/tools/android_tools.py` (khud padha) |
| FreeLLMAPI ka apna provider plugin — author "Radhe Solanki (Boss)", "158 Models" | `repo/plugins/model-providers/freellmapi/plugin.yaml` (khud padha) |
| Nous Portal ki majboori hatayi — self-hosted/direct API mode | `repo/REENGINEERING_VERIFICATION.md` §9 (`hermes_cli/portal_cli.py` ka zikr) |
| Tests: 35/35 pass ka dawa (Android 15, Python 3.14.6 par, 2026-10-10) | `repo/REENGINEERING_VERIFICATION.md` §2 — **yeh dastavej ka dawa hai, maine test nahi chalaya** |

**Ek tanav wali baat:** verification dastavej §4 kehta hai ki Android par
`gateway/run.py` ka `start_gateway` persistent HTTP gateway daemon ko
rokta hai. Lekin phone par Jenna ka chat system isi gateway ke api_server
(port 8642) par chalta aaya hai. Dono baatein ek saath kaise chalti hain —
yeh maine code khol kar pakka NAHI kiya (Phase 3 ka kaam hai).

---

## 2. Baked zip — `~/workspace/own-app-lab/sources/hermes/baked/`

Folder me 3 cheezein hain:

| File | Aakar | Kya hai |
|---|---|---|
| `hermes-source.zip` | **90,906,608 bytes (~87 MB)** | Hermes ka band source snapshot — **khola NAHI gaya (safety niyam)** |
| `INSTALL_NOTES.md` | 5,548 bytes | Phone par lagane ki hidayat (Hissa 2) |
| `jenna-hissa2-install.sh` | 27,981 bytes, 628 lines | Phone ke Termux me chalne wali install script (8 steps) |

**Project records ke hisaab se** (yeh baat mujhe kaam ke saath di gayi
thi): yeh zip isi repo wali nasl se bana tha aur Jenna app ke **jenna5
build** ke andar phone par gaya tha — phone par chalne wala Hermes yahi
hai.

### Notes aur asal file me ek farak pakda gaya ⚠️

`INSTALL_NOTES.md` zip ko **36 MB** batata hai aur uski sha256
`c4749a0b0dd95115edbc8a219ebdded5b3aa54c855139cd4e037b427aebb5f2c`
likhta hai. Lekin folder me rakhi asal zip **90,906,608 bytes** ki hai —
36 MB se kahin badi. Matlab ya toh notes purane zip ke hain aur zip baad
me badla gaya, ya notes me galti hai. **Zip ke andar kya hai aur uski
asal hash kya hai — yeh pakka NAHI kiya gaya** (zip kholna/hash karna is
phase ke safety niyam se bahar tha).

### "v4.8.2 wala lock" — matlab saaf nahi

Notes aur script dono zip ko "v4.8.2 wala FIXED snapshot" kehte hain.
Par repo ka apna version-era v0.20.x hai (upar dekho). Isiliye "v4.8.2"
Hermes ka release number lagta NAHI hai — yeh Jenna/Rin project ke
us samay ke lock/configuration ka nishan lagta hai. **Pakka matlab
kahin likha nahi mila — andaaza mat lagana, Phase 3 me confirm karna hai.**

### Install script se pakki baatein (script ko text ki tarah padha)

Saboot: `baked/jenna-hissa2-install.sh` (Step 6–8) aur
`baked/INSTALL_NOTES.md`.

- Zip phone par `$HOME/hermes-agent` me khulta hai; script zip ke andar
  upar ki folder ka naam `hermes-agent/` ummeed karti hai.
- Zip na mile toh fallback: `https://github.com/radhesolanki319-pixel/Hermes-agent-`
  se git clone (user ka apna repo).
- Install ka tareeka: `uv sync --locked --extra termux`; Python **3.14**
  hona shart hai (nahi toh script wahi ruk jata hai).
- Phone par config aisi banti hai (`~/.hermes/config.yaml`, sirf pehli
  baar): provider = `custom`, base_url = FreeLLMAPI ka `/v1` address,
  model = `qwen3-235b`. Key config me NAHI likhti — key
  `~/.jenna/freellmapi.key` file se env me aati hai.
- Persona: `~/.hermes/SOUL.md` Jenna persona file se banta hai.

---

## 3. Repo copy vs baked zip — text saboot se pakke farak

| Baat | Repo copy | Baked zip |
|---|---|---|
| Roop | Pura dev tree (242 MB): tests, website, desktop app, docs sab andar | Band snapshot (~87 MB file); andar ki list **dekhi nahi** |
| psutil wala lock | `repo/uv.lock` me psutil ke **do** roop hain: PyPI wala 7.2.2 (non-Android) aur **git se pin 8.0.0 (Android marker par)** — grep saboot, `uv.lock` line 2365–2366, 4996–4998 | Notes/script kehte hain zip wala lock "fixed" hai — psutil PyPI se |
| Install script ki lock jaanch | Script ki jaanch (Step 6) kisi bhi psutil block me git source dekhte hi **ruk jati hai** (`hermes-lock-psutil-git-pinned`) | — |

**Iska seedha matlab:** is repo copy ka `uv.lock` install script ki apni
jaanch par **fail hoga**, kyunki usme Android-marker wala psutil git-pin
maujud hai. Toh ya toh zip ke andar ka lock is repo copy ke lock se
**alag (sudhra hua)** hai, ya jaanch purane lock-aakar ke hisaab se bani
thi. Zip khole bina kaun si baat sahi hai — **pakka nahi kaha ja sakta.**
Yeh Phase 0 ki sabse zaroori khoj hai: repo copy aur phone par gaya
snapshot ek jaise mat samajhna.

Baaki file-dar-file farak (kaun si file zip me hai/NAHI hai) **pakka
nahi kiya gaya** — zip ki andar ki list dekhna safety niyam ke khilaf
tha is phase me.

---

## 4. Phone par chalta version

- Project records + install script ke hisaab se: phone par Hermes
  `$HOME/hermes-agent` me laga hai (Jenna app ke Termux ke andar),
  config `~/.hermes/config.yaml`, provider `custom` → FreeLLMAPI,
  model `qwen3-235b`.
- Phone ki asal haalat (kaun si files waha asal me hain, gateway chalta
  hai ya nahi) is phase me **jaanchi nahi gayi** — woh bridge wali
  jaanch alag se hoti hai (Phase 5 ka pehla case study wahi hai).

---

## 5. Kya pakka NAHI ho paya (saaf list)

1. Zip ke andar ki file-list aur asal sha256 — zip khola/hash nahi kiya.
2. "v4.8.2" nishan ka pakka matlab.
3. Repo copy aur zip ke beech file-dar-file farak.
4. Zero-daemon guard (gateway band) aur phone par chalta api_server —
   dono ek saath kaise, code khol kar nahi dekha.
5. Verification report ke 35/35 test-pass jaise daawe — dastavej par
   bharosa kiya hai, khud nahi chalaye (chalana mana bhi tha).

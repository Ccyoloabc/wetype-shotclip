# ShotClip — screenshot → clipboard module for WeType (LSPatch)

One job only: when the user takes a system screenshot on the phone,
copy that image into the Android system clipboard automatically, so
WeChat Input Method's own cross-device clipboard sync carries it to the
Windows PC (Ctrl+V). No typing / dictionary / sync logic is touched.

- Target host: `com.tencent.wetype` 3.3 (LSPatch-patched build, core 1.10.1)
- Hook: `Application.onCreate` in the `:hld` process + `WxHldService.onCreate`
  (the `BIND_INPUT_METHOD` service), register a `ContentObserver` on
  `MediaStore.Images.Media`, filter `*/Screenshots/*`, dedup by SHA-256 +
  `DATE_ADDED`, write `ClipData.newUri` to `ClipboardManager`.
- No Root required on the phone: the module is injected with LSPatch
  (see coordinator notes in `../PLAN.md`); LSPatch loads it at app start.
- Build: GitHub Actions (`.github/workflows/build-module.yml`) produces
  `app-release.apk`. Injection into `origin.apk` + signing happens on the
  coordinator VM with the LSPatch CLI, alongside the two existing modules
  (`BetterWXType`, `Unlock MIUI IME`).

## Repo layout
- `app/src/main/java/com/yolo/shotclip/MainHook.java` — the whole module
- `app/src/main/assets/xposed_init` — `com.yolo.shotclip.MainHook`

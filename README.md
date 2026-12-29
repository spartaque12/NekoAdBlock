# NekoAdBlock

Minimal LSPosed module blocking Telegram sponsored messages in Nekogram (tw.nekomimi.nekogram).

Layered, obfuscation-resistant:
1. TL layer: blocks `messages.getSponsoredMessages` at `ConnectionsManager.sendRequest` by request class name.
2. Fetch layer: nulls `getSponsoredMessages*` accessors (non-obfuscated forks).
3. Render layer: no-ops `ChatActivity.addSponsoredMessages` (non-obfuscated forks).

Build: GitHub Actions (`.github/workflows/build.yml`) or locally `./gradlew assembleDebug`. Enable in LSPosed for Nekogram only, force-stop Nekogram.

# NekoAdBlock

Minimal LSPosed module blocking Telegram ads in Nekogram (tw.nekomimi.nekogram): sponsored messages in channels, bots and videos, News feed ads, and sponsored search results.

How it works:
1. Network layer: drops ad requests in `ConnectionsManager.sendRequest` by TL constructor id. The id is read from what the request writes when it serializes, so renamed classes don't matter and no class names need updating.
2. Named layers for non-obfuscated forks: `MessagesController.getSponsoredMessages` and `ChatActivity.addSponsoredMessages`.

After a Nekogram update, check the LSPosed log for `request ids readable: true`.

Build: GitHub Actions (`.github/workflows/build.yml`) or locally `./gradlew assembleDebug`. Enable in LSPosed for Nekogram only, force-stop Nekogram.

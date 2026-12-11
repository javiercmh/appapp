# Claude Code in Termux

App² can send text requests to an existing, signed-in Claude Code installation on the same Android device. The experimental provider uses Claude Sonnet 5.5 at medium effort. Claude Code uses the account you selected in Termux and handles billing and authentication.

## Set up the provider

1. Use [Termux from F-Droid or GitHub](https://github.com/termux/termux-app#installation). Termux's Play Store build may differ. The helper expects the existing Claude Code launcher at `$PREFIX/bin/claude`, the path used by the [community Android installer](https://github.com/ferrumclaudepilgrim/claude-code-android). App² does not install or update Claude Code. The community launcher is separately maintained and may modify the Linux binary for Android compatibility.
2. In Termux, run `claude --version` and `claude auth status`. If needed, run `claude auth login` and select your subscription. The installed CLI must support Sonnet 5.5 and the text-only flags in the helper.
3. Copy [the App² helper](../scripts/app2-claude-termux) to Termux. Install it from its downloaded location with `install -D -m 700 app2-claude-termux ~/.local/bin/app2-claude`. The helper needs `flock` and `timeout` from Termux's `util-linux` and `coreutils` packages.
4. Set `allow-external-apps=true` in `~/.termux/termux.properties`. In Android settings, open **Apps → App² → Permissions → Additional permissions** and allow App² to run commands in Termux.
5. In **App² → Settings → AI**, add **Claude Code (Termux)** and select **Verify and add**. This checks sign-in without generating text. Open a subapp such as LingoMage and pick **Claude Sonnet 5.5** before generating.

Requests are sent as text through standard input. The helper starts Claude Code with built-in and MCP tools disabled and session saving off. A generation has a ten-minute Termux deadline. Cancelling in App² discards the result and stops waiting. Termux may continue that command until it exits or times out. The helper admits one generation at a time.

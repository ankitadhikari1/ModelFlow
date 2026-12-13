# ModelFlow browser setup

Your computer (macOS, Windows, or Linux) hosts ModelFlow and opens the terminal chat. The terminal and website share one active conversation. You can start a chat, reopen a saved conversation, send messages, and respond to approval requests from either device.

## 1. Start the terminal chat and website together

With the installed `modelflow` command, run `modelflow --browser` (or turn browser access on in `modelflow setup`) and skip to the PIN step below.

If the browser-only instance is running from an earlier setup, stop it in its launch window first. Remove `CHATBOT_CLI_ENABLED=false` if you saved that setting. Open a terminal on the host, run the following commands from the project folder, and leave the window open.

macOS and Linux:

```bash
SPRING_PROFILES_ACTIVE=remote ./ModelFlow.command
```

Windows (PowerShell):

```powershell
$env:SPRING_PROFILES_ACTIVE = "remote"; .\ModelFlow.cmd
```

On the same computer, open `http://127.0.0.1:8765`, enter the four digits shown next to **Browser PIN** in Terminal, and select **Connect**. The display hides after 30 seconds. Run `/browser-connect` to show the current PIN for another 30 seconds. Run `/browser-connect refresh` to generate a new PIN, including after a successful sign-in or five failed attempts.

## 2. Configure a backup token (optional)

If `MODELFLOW_REMOTE_TOKEN` is already set in `.env`, choose **Use access token instead** and enter that token. To set one up, run `openssl rand -hex 32` (on Windows PowerShell: `$b = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); -join ($b | % { $_.ToString('x2') })`), save the output as `MODELFLOW_REMOTE_TOKEN` in `.env`, and restart ModelFlow.

## 3. Open the website from your phone (optional)

With the `modelflow` command, run `modelflow setup` and answer yes to **browser & phone access**. Setup installs Tailscale if needed and signs it in. Otherwise, install Tailscale from [tailscale.com/download](https://tailscale.com/download) and sign in.

1. On your phone, install the Tailscale app and sign in with the same account.
2. In the ModelFlow terminal, type `/phone`. ModelFlow runs `tailscale serve` for you and shows a private `https://…ts.net` address. The first time, Tailscale may ask you to turn on HTTPS for your network; follow the link it shows.
3. Open that address in your phone’s browser, enter the browser PIN or backup token, and tap **Connect**. In Safari, you can optionally add the website to your Home Screen from the Share menu.

After your first visit, the browser keeps a small offline page. If you open the address while ModelFlow isn't running, your computer is asleep, or Tailscale is off, that page explains what to check instead of showing a blank screen, and it opens ModelFlow by itself once the computer is reachable again. While a chat is open, a banner shows when the connection drops.

`/phone off` stops sharing, and sharing also stops when ModelFlow exits. Only devices signed in to your Tailscale account can open the address. [Tailscale Serve](https://tailscale.com/docs/reference/tailscale-cli/serve)

## 4. Use the shared chat from either device

- Tap **+** to start a new chat or choose from **Recent chats** in the browser. The terminal switches to the same chat. From the terminal, run `/new` to start a fresh chat or use `/history` to find a saved chat ID, then run `/resume <id>` to open it on both devices.
- Send a message from either device. Both show the message and reply as it arrives. A request that needs permission shows **Waiting for approval** in the browser and displays its approval ID in the terminal.
- Tap **Approvals**, read the action, and choose **Approve once** or **Reject**. You can also type `approve <id>` or `deny <id>` in the terminal. The first valid decision wins. Pending requests expire after five minutes by default.
- Tap **Stop** in the browser or press **Ctrl+C** in the terminal to stop the current request. A reply stays with the chat where it started if you change chats while it is running.
- You can close the browser and reopen the conversation later. ModelFlow keeps working on the Mac. Make sure the Mac stays awake, online, and running ModelFlow.

## 5. Verify that chats and approvals sync both ways

To test with a disposable file, run these commands in the second Terminal tab on the Mac.

```bash
modelflow_test_file=$(mktemp "$HOME/Desktop/mf-approval.XXXXXX")
printf 'original\n' > "$modelflow_test_file"
printf '%s\n' "$modelflow_test_file"
```

Send this prompt in the **phone browser**, using the full file path printed on the Mac.

> Use your `createFile` tool to overwrite `<the full path>` with the text `browser-approved`. Ask for my approval before changing it.

1. Check that the phone’s message and the approval prompt appear in the Mac terminal. Tap **Reject** in the browser, then check that the rejection appears in the terminal. In the second Terminal tab, run `cat "$modelflow_test_file"` and confirm that it still says `original`.
2. Send the same prompt again. In the ModelFlow terminal, type `approve <id>` with the ID shown for the new request. Confirm that the request disappears from **Approvals** on your phone and that the file now says `browser-approved`.
3. Send a follow-up from the Mac terminal. Confirm that the message and reply appear on your phone as the reply streams.
4. Start a new chat on your phone and watch the terminal switch. Use `/history` and `/resume <id>` in the terminal to reopen the test chat, then confirm that the browser switches back.
5. If you plan to connect away from home, repeat the browser test with Wi-Fi turned off on your phone and Tailscale connected over cellular.


## Generate and download images

Choose **Image** in the composer, enter a prompt, and send it. You can also use `/image <prompt>`. ModelFlow saves the prompt and the image in the chat. Use **Download PNG** under the image to save a copy to your device.

Open **Generated images** from the sidebar or workspace menu to view and download images from all chats.

The gallery also shows images made with `/image <prompt>` in the terminal. Both interfaces save PNGs in `generated_image/` at the project root and use the existing OpenAI API key.

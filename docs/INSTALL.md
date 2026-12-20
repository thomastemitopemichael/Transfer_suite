# Install and first use

Transfer moves files between a Windows PC and an Android phone over your home Wi-Fi. Nothing goes through the internet.

**You need:** Windows 10 or 11, an Android phone with Android 7.0 or newer, and both on the same Wi-Fi network.

## 1. Install on the PC

1. Download the `.exe` installer from the latest release and run it.
2. Windows SmartScreen may say *"Windows protected your PC"*. The installer is not code-signed yet, which is why. Click **More info**, then **Run anyway**. You can compare the file against `SHA256SUMS.txt` from the release if you want to be sure it is the one that was published (`certutil -hashfile <file> SHA256` in a terminal).
3. Open **Transfer**. If Windows Firewall asks, tick **Private networks** and click **Allow access**. Without this the phone cannot reach the PC.

## 2. Install on the phone

1. On the phone, open the release page and download the `.apk`.
2. Open the downloaded file. Android will ask you to allow installs from your browser (or Files app) the first time; allow it for this install.
3. Open **Transfer**. If it asks to show notifications, allow it: that is how you see progress and results when the screen is off.

## 3. Pair them (once)

1. On the PC, click **Phones**. A QR code is shown.
2. On the phone, tap **Scan QR code** and point the camera at the PC screen.
3. A window opens on the PC asking *Allow this phone?* Click **Allow**.

After that the phone reconnects by itself whenever both are on the same Wi-Fi, even if the PC's address changes.

## 4. Send files

- **Phone to PC (Simple mode):** tap **Send to PC**, pick files. Or in Gallery or Files, select files, tap **Share**, and choose **Transfer**. They arrive in `Downloads\Transfer` on the PC, and Windows shows a notification.
- **PC to phone, or browsing (Pro mode):** on the phone, switch to **Pro**. *This phone* and *My PC* tabs show both file systems. Long-press to select, **Copy**, switch tab, **Paste**. In the PC window, drag files between the two panes, or select and use Ctrl+C and Ctrl+V.
- Progress, speed and time left appear in the **Transfers** tab (phone) and the bar at the bottom of the PC window. You can **Pause**, **Resume**, **Cancel** or **Retry** any transfer. If Wi-Fi drops, it continues from where it stopped.

## Permissions the phone asks for, and why

| Permission | Why |
|---|---|
| Camera | Only to scan the pairing QR code. |
| All files access (Android 11+) or Files and media (Android 7-10) | To browse the phone's folders and to save files you receive. Simple mode's Send to PC works without it; Pro mode needs it. |
| Notifications | Progress and "finished" messages. |
| Run in the background | Keeps big transfers going with the screen off. Allow it when the app asks. |

## If something does not work

| What you see | What to try |
|---|---|
| Phone says "Not connected" | Check the PC app is open and both are on the same Wi-Fi. The phone retries by itself. Tap **Try now** to retry immediately. |
| Still not connecting after a minute | Some routers (guest networks, "AP isolation", some office or hotel Wi-Fi) stop devices from seeing each other. Turn on the phone's **hotspot** and connect the PC to it, then pair again. |
| Connection works for the phone but nothing happens on the PC | Windows Firewall may be blocking the app. Open *Windows Security → Firewall → Allow an app*, and tick **Private** for Transfer. |
| "The PC did not allow this phone" | The request was denied or the phone was removed. Scan the QR code again and click **Allow**. |
| "Storage access has not been allowed" | In the phone's Pro mode, tap **Allow access**, or turn on *All files access* for Transfer in Android settings. |
| Large transfer stops when the screen turns off | Accept the "Keep big transfers running" prompt, or in Android settings set Transfer's battery use to **Unrestricted**. |
| Installing the APK is blocked | Android settings, search for *Install unknown apps*, allow it for the app you downloaded the APK with. |

## Removing a phone, updating, uninstalling

- **Remove a phone:** PC window, **Phones**, **Remove**. It disconnects immediately and must be paired and allowed again.
- **Update:** install the newer `.exe` or `.apk` over the old one. Pairing is kept (for the APK, as long as it is signed with the same key as the one you installed).
- **Uninstall:** use *Settings → Apps* on both devices.

## About security

- Connections are encrypted. The phone only talks to the PC whose certificate it saw in the QR code, so other devices on the Wi-Fi cannot pose as your PC.
- A new phone needs your click on the PC, and each phone gets its own revocable key.
- An allowed phone can see all the PC's files that your Windows account can see. Only allow your own devices, and remove a phone you no longer use.

## Phone says "Failed to connect" even though the QR scan worked

The scan only proves the phone read the code. Connecting needs the PC to accept the phone's connection.

1. **Set the Windows network to Private.** Settings, Network & Internet, Wi-Fi, click the connected network, then choose **Private**. New networks (including a phone hotspot) default to Public, where the firewall blocks Transfer.
2. **Or allow the app on Public networks.** Windows Security, Firewall & network protection, Allow an app through firewall, tick **Private and Public** for Transfer.
3. **Same network.** If the phone is the hotspot, the PC must be connected to it. If both use a router, some routers have "client isolation" that blocks devices from seeing each other; use the phone's hotspot instead.
4. **Quick test.** In the phone's browser open `https://<PC address>:47890` (the address is shown in the PC app). A certificate warning means the network path works. A timeout means the firewall or network is blocking it.

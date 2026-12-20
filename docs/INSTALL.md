# Install and first use

Transfer moves files between a Windows PC and an Android phone over your home Wi-Fi. Nothing goes through the internet.

**You need:** Windows 10 or 11, an Android phone with Android 7.0 or newer, and both on the same Wi-Fi network.

## 1. Install on the PC

1. Download the `.exe` installer from the latest release and run it.
2. Windows SmartScreen may say *"Windows protected your PC"*. The installer is not code-signed yet, which is why. Click **More info**, then **Run anyway**. You can compare the file against `SHA256SUMS.txt` from the release if you want to be sure it is the one that was published (`certutil -hashfile <file> SHA256` in a terminal).
3. Windows asks for permission to install for all users. Allow it: the installer adds a Windows Firewall rule for Transfer so phones can connect, and you will not be asked again. (If you skipped the prompt or used the `.msi`, tick **Private networks** and click **Allow access** when Windows Firewall asks the first time.)
4. Open **Transfer**.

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

## Settings, sorting and protected folders

- **Settings** (button at the top of both apps): ask before closing, hide technical details such as addresses and error codes, and a list of **protected folders**.
- **Protected folders** and everything inside them are hidden and cannot be opened, sent, received, renamed or deleted through Transfer, from either device. Each device keeps its own list: protect a PC folder in the PC's Settings (or right-click a folder, **Protect this folder**), and a phone folder in the phone's Settings. A folder that contains a protected folder cannot be renamed or deleted either, so protection cannot be lost by accident.
- **Sort** each file list by name, newest, oldest, size or type. The choice is remembered.
- **Back and Forward** buttons (and Alt+Left / Alt+Right, or the mouse side buttons, on the PC) move through folders you visited. On the phone, the Back button does the same before it offers to close the app.
- **Full screen**: on the PC, the corner button on a pane makes it fill the window (Esc to go back) and F11 toggles full screen for the whole window. On the phone, **Full screen** on the file tabs hides the header, tabs and system bars.
- The first time the phone app opens it explains and asks for file access.

## Phone says "Failed to connect" even though the QR scan worked

The scan only proves the phone read the code. Connecting needs the PC to accept the phone's connection.

1. **Update both apps** and scan a fresh QR code. The newer phone app tries every address the PC has and uses the one that answers; older builds tried a single address that can go stale when a hotspot changes its address range.
2. **Same network.** If the phone is the hotspot, the PC must be connected to it. If both use a router, some routers have "client isolation" that blocks devices from seeing each other; use the phone's hotspot instead.
3. **Firewall.** If you installed with the `.exe`, the rule is added for you. Otherwise allow Transfer in Windows Security, Firewall, **Allow an app through firewall**, for Private and Public networks.
4. **Quick test.** In the phone's browser open `https://<PC address>:47890` (the address is shown in the PC app). A certificate warning means the network path works. A timeout means the firewall or network is blocking it.

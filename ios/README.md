# Flux for iPhone and iPad

The SwiftUI app connects to an existing [Flux server](https://github.com/vibecook-dev/flux). Use the web client to add libraries, run scans and manage devices. The app uses Apple frameworks and requires iOS or iPadOS 17 or later.

## Run the app

1. Open `ios/Flux.xcodeproj` in Xcode 16 or later and select the **Flux** scheme.
2. Choose an iPhone or iPad simulator and press **Run**. For a physical device, choose your team under **Signing & Capabilities** and change the bundle identifier if Xcode asks for a unique one.
3. Enter the server URL, including the scheme and port. Allow local network access when prompted. If the first request fails while the permission prompt is open, tap **Connect** again.

## Choose an address

| Where you’re watching | Server setup | Address in the app |
| --- | --- | --- |
| Simulator on the server Mac | The default loopback listener normally grants Owner access. | `http://127.0.0.1:8096` |
| iPhone or iPad on your private Wi-Fi | Start Flux with `--lan 0.0.0.0:8097` or set `lan = "0.0.0.0:8097"` in its configuration. Allow the port through the firewall on the private network. | Use the computer’s LAN address, such as `http://192.168.1.20:8097`. |
| Tailscale | Connect the Tailscale app on your device to the same tailnet. Enable **Secure link (HTTPS)** in Flux. A server using the computer’s Tailscale can also use `--tailnet system --tailnet-https`. | Use the HTTPS URL shown by Flux, such as `https://media.example.ts.net:8096`. |

Keep the owner listener bound to loopback. Anyone who can reach the LAN listener can browse and play media. Anonymous viewers share watch history. Plain HTTP exposes any device key to observers on the network. Prefer HTTPS for pairing and remote access. Tailnet HTTPS requires MagicDNS and HTTPS certificates in Tailscale.

## Pair or switch servers

A LAN address is enough for anonymous playback. To pair a trusted device, create a one-time link under **Libraries → Owner devices → Add a device** in the web client, or run `flux-server owner-link` on the server. Paste the complete link into the connection field, tap **Review link** and check the host before confirming. A claimed link grants the inviting account’s role. If the server already identifies you, Flux retains your role and leaves the link unused.

The app saves one server address and its optional device key in this device’s Keychain. The one-time token goes only in the claim body. The app sends the key only to the paired API origin and omits it from artwork and playback URLs.

Use **Server → Disconnect** to forget the connection locally. If the server is offline, cancel reconnecting and tap **Forget saved server**. Flux asks before replacing a paired server. To revoke a key on the server, remove the device under **Owner devices** in the web client.

## Watch media

- **Home** shows where to resume, the next unplayed episode and recently added titles. Pull down to refresh.
- Video libraries support sorting, watch-state and format filters, and folders. **Search** finds video titles across libraries.
- Open [Photos & Videos](../docs/PHOTOS.md) in **Folders** to browse directories, **Gallery** to see everything in a grid, or **Timeline** to jump to a month. The separate **All**, **Photos** and **Videos** row works in all three views. In Folders and Gallery, search by name or year and use the filter and sort menus. **Colour** starts a background pass on the server. Tap **Refresh colours** to update the order. A **Photos** library opens directly in its timeline.
- Tap a clip to play it. Tap a picture to open it, swipe in the current sort order, zoom and drag to pan. The app requests small thumbnails and a larger preview when needed. Use the web client to download originals. Every server viewer can access originals, including their embedded location data.
- Open a title to choose a version, audio track, subtitle or chapter. AVPlayer plays supported MP4 and MOV files directly. Other formats and explicit track choices use HLS. Picture subtitles require the server to transcode the video.
- Use the system controls to seek and the AirPlay picker to change destinations. After an interruption, **Try again** uses the latest known local position. If saving progress fails, tap **Retry** before closing to avoid losing your place.

Playback needs a server connection. Offline downloads and picture in picture are unavailable. The app relies on the separate Tailscale app for tailnet access.

## Build and test

Xcode compiles `Flux/` and `FluxCore/` into the app. Swift Package Manager tests the same core sources separately. Run the portable tests from the repository root with Swift 5.9 or later.

```sh
swift test --package-path ios
```

The macOS CI workflow runs the package tests and builds the unsigned app for the iOS Simulator. To reproduce the build on a Mac, run the following command from the repository root.

```sh
xcodebuild -project ios/Flux.xcodeproj -scheme Flux \
  -configuration Debug -destination 'generic/platform=iOS Simulator' \
  CODE_SIGNING_ALLOWED=NO build
```

The live integration test skips itself during a regular package test. Run it separately with Python 3, ffmpeg with libx264, Swift and a Flux server executable.

```sh
python3 ios/Scripts/smoke-test.py /path/to/flux-server
```

The script generates clips and an SRT file, starts a temporary loopback-only server with its own catalog, and checks pairing, pagination, search, direct MP4 and HLS bytes, WebVTT captions, alternate audio selection, resume and watched state. It stops the server and removes its temporary files on exit.

### Before distribution

Test on Apple hardware to verify layout, decoding and audio routing.

1. Pair, relaunch and check **Server** for the expected identity. Cancel a failed reconnect and try again.
2. Scroll past 60 titles, mark two titles watched in Search, then return to Library. Check both badges and the scroll position. Try a show, a season and a video subfolder.
3. Play an MP4 and an MKV. Seek, rotate the device, interrupt networking and retry. Verify the resumed position, chapters, alternate audio and subtitles.
4. Check AirPlay, HDR and SDR versions, large text, VoiceOver and iPad split view. Disconnect and confirm the app returns to the connection form.

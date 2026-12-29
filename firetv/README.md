# Flux for Fire TV

A native Kotlin app for watching a [Flux server](https://github.com/vibecook-dev/flux) on Fire TV, built with Compose for TV and Media3. Use the web client to add libraries, run scans and manage devices.

It needs Fire OS 6 or later, which is Android 7.1. The app has never run on a real Fire TV. It has been tested only on a computer and an emulator, as [Build and test](#build-and-test) describes. Try the [device checks](#check-it-on-a-fire-tv) before you rely on it.

**Vega OS isn't supported.** The Fire TV Stick 4K Select (2025), Stick HD (2026) and Stick 4K 3rd generation (2026) run Vega OS, which can't install Android apps. **Settings → My Fire TV → About** shows which system a device has.

## Install

1. Download `flux-<version>-firetv.apk` from a [Flux release](https://github.com/vibecook-dev/flux/releases). Releases up to 0.1.0-alpha.4 don't have it.
2. On the Fire TV, open **Settings → My Fire TV → Developer options** and turn on **ADB debugging**. If you don't see developer options, open **About** and press Select seven times on the device's name.
3. Find the Fire TV's IP address under **About → Network**, then connect and install from your computer with [adb](https://developer.android.com/tools/releases/platform-tools). Accept the prompt on the TV.

   ```sh
   adb connect 192.168.1.50:5555
   adb install -r flux-<version>-firetv.apk
   ```

Turn ADB debugging off again when you have finished. The app doesn't update itself. Install the next version the same way, and it keeps its server.

To build it yourself, you need JDK 21 and the Android SDK, both of which come with Android Studio. Run this from this folder, then install `app/build/outputs/apk/debug/app-debug.apk`. If Gradle can't find the SDK, set `ANDROID_HOME` to its location.

```sh
./gradlew :app:assembleDebug
```

A build of your own has another signature, so Android won't install it over a release, or the other way round. Uninstall the app first. That also deletes the saved server.

## Connect to a server

By default, Flux answers only the computer it runs on. Give the TV a way in, then enter the address in the app with the scheme and port.

| Where the server is | Server setup | Address in the app |
| --- | --- | --- |
| Your home network | Start Flux with `--lan 0.0.0.0:8097` or set `lan = "0.0.0.0:8097"` in its configuration. Allow the port through the firewall on the private network. | `http://192.168.1.20:8097` |
| Docker on your home network | Publish port 8096 and list the host's own address in `FLUX_ALLOW_HOSTS`, as [INSTALL.md § Host names](../docs/INSTALL.md#host-names) explains. | `http://192.168.1.20:8096` |
| Tailscale | Connect the Tailscale app on the Fire TV to the same tailnet and turn on **Secure link (HTTPS)** in Flux. | The HTTPS address that Flux shows |

Flux refuses host names it doesn't know. Outside Docker it knows its own addresses, host name and `<hostname>.local`. Allow any other name with `--allow-host`.

Anyone who can reach the LAN listener can browse and play media. Plain HTTP also sends the device key unencrypted, so use it only on a network you trust.

### Whose watch history

- **With an address on your home network**, the TV is anonymous. It shares one watch history with every other anonymous viewer.
- **With an owner link for that address**, the TV gets a watch history of its own, separate from the owner's. It also gets the role of the person who made the link, so it can manage the server through the API. Only do this on a TV you trust.
- **Over Tailscale**, Flux knows the TV by the account its Tailscale app is signed in with, and the TV shares that account's watch history and role. With your own account it is an owner. An owner link changes nothing there.

Create the link under **Libraries → Owner devices → Add a device** in the web client, or with `flux-server owner-link`. It works once, within 24 hours. It is long, so with ADB connected you can open the address field on the TV and type the link from your computer:

```sh
adb shell input text "'http://192.168.1.20:8097/own#...'"
```

The app stores the address and device key in its private storage and leaves them out of backups. It sends the key only to that server's API, never with artwork or video. **Server → Forget server** deletes them from the TV. To revoke the key as well, remove the TV under **Owner devices** in the web client.

## Watch

- **Home** shows where to resume, the next episode and recently added titles. **Library** sorts and filters, and opens folders in video libraries. **Search** covers every library and matches the start of words.
- Open a title to choose a version, audio track, subtitles or chapter.
- While something plays, Left and Right skip ten seconds, and faster when held. Select pauses, and Up or Down shows the controls. The remote's play, pause, rewind and fast-forward buttons work whether or not the controls are showing.
- The app tells the server which formats the TV can play. It streams the original file when the TV can play it, and otherwise asks the server to repackage or convert it. The player shows which one it got. Picture subtitles need a conversion, except PGS tracks inside a film that plays directly: the player draws those itself.

The app doesn't start the next episode by itself, match the TV's frame rate or download anything.

## Build and test

`core/` is plain Kotlin with no Android in it: the API client, the connection rules and the choice of what to play. `app/` is the Fire TV app. The core's tests need only JDK 21:

```sh
./gradlew -p core test
```

The app's tests open the whole app, press the remote's buttons and play a short clip from a fake server, on Android 9. The most important ones also run on 7.1, 11 and 16. They use Robolectric, so they need the SDK but no emulator. Decoders are faked, so these tests can't show whether a TV plays a format.

```sh
./gradlew :app:lintDebug :app:testDebugUnitTest :app:assembleDebug
```

CI runs both. It also starts the release build on an emulator of Android TV 7.1, which shows that the app installs and opens there, and nothing about playback. [RELEASING.md](../docs/RELEASING.md) describes how the app is signed and released.

Another test plays from a real server. It needs Python 3, ffmpeg with libx264 and libx265, and a Flux server executable:

```sh
python3 scripts/smoke-test.py /path/to/flux-server
```

The script makes clips, starts a temporary server that only this computer can reach, and removes both when it ends.

### Check it on a Fire TV

1. Connect with an address, restart the app, then pair with an owner link. **Server** should show who the TV is signed in as.
2. Move through every screen with the remote. The focus should always be visible, and Back should return to the title you came from.
3. Play an MP4 and an MKV. Skip, change audio and subtitles, press Home in the middle, then resume.
4. Play 4K, HDR and surround files with a receiver connected. The player shows whether each one is direct play.
5. Unplug the server's network during a film and try again.

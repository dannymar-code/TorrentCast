# TorrentCast

An ad-free Android app that plays a magnet link on your Chromecast while it downloads. It can also download any other kind of file from a torrent to your phone.

It is built on [Relay](https://github.com/dannymar-code/Relay), so it can also cast the videos already on your phone, in more or less any format.

**[Download the latest APK](https://github.com/dannymar-code/TorrentCast/releases/latest/download/TorrentCast.apk)** (Android 9 or later)

## Using it

1. Copy a magnet link and tap **Paste**, tap the link in your browser, or open a `.torrent` file.
2. Pick a video if there are several.
3. Choose your TV. It starts once there is a short head start. Tapping outside while it loads moves it to a bar at the bottom, where it carries on.

**Download to this phone** keeps a video instead, to cast whenever you like. **Choose files to download** lists everything in a torrent, so you can tick music, documents, subtitles or anything else. Torrents without any video go straight to that list.

The *Downloads* page shows what is on its way and everything you've kept, with ways to open, share and delete it. Downloads run one after another, carry on in the background, and give way to whatever you're watching. (Android 10 or later.)

| Kind of file | Where it goes |
| --- | --- |
| Videos | `Movies/TorrentCast` |
| Music | `Music/TorrentCast`, in a folder for each torrent |
| Subtitles | Beside the videos (among the downloads on Android 10) |
| Everything else | `Download/TorrentCast`, in a folder for each torrent |

Programs, such as `.apk` and `.exe` files, are a common way to spread viruses. They're marked, are never ticked for you, and TorrentCast doesn't open them.

Pause and Stop are in the bar at the bottom, on the torrent in the list and in the notification. For a series, the list of episodes shows what you've watched and what's next, and you can tick episodes yourself.

Torrents and the videos on your phone each have their own page. Torrents you've played stay listed, with where you got up to, so you can open them again without the link.

Only download things you have the right to.

## How it works

Torrents normally arrive in a jumbled order. TorrentCast asks for the beginning first, then the very end (where many files keep their index), then everything in order from wherever you are watching. A jump moves the download there too, and what was skipped is filled in later.

The converter and the TV read the video through a small web server in the app. If they get to a part that hasn't arrived, they are made to wait for it.

- It only downloads over Wi-Fi, unless you tap **Use mobile data** for a particular video or download.
- It downloads and shares only while a video is open or playing.
- What you only watch is temporary. It is deleted as soon as you stop, open something else instead, or next open the app. Coming back later downloads again from where you stopped.
- If the download can't keep up, it waits for more and carries on from the same place.

## Known limits

- It can't cast music. Downloaded music opens in your music app, which may be able to.
- Text subtitles inside a video can be chosen only once all of it has downloaded. Separate subtitle files in the torrent, or on your phone, work straight away.
- To let a slow download get ahead, start it and pause. Stopping it throws away what has arrived.
- HDR videos look washed out, and 4K files are scaled to 1080p, which only fast phones can do in real time.

## Layout

- `torrent/` is the torrent client and the logic for downloading in order. Tested against a second client on the same machine.
- `core/` decides how to send a video, runs FFmpeg and serves the result. From Relay.
- `app/` is the Android app and Google Cast connection.
- `native/` builds FFmpeg and two small helpers from source.
- `.github/workflows/build.yml` builds the APK and tests it on emulators.

## Licences

The APK contains FFmpeg and x264, built under the GNU GPL version 2 or later, and dav1d (BSD 2-Clause). They run as separate programs, and `native/build.sh` is the exact recipe used to build them. Torrents are handled by [libtorrent](https://libtorrent.org) (BSD 3-Clause) through [libtorrent4j](https://github.com/aldenml/libtorrent4j) (MIT).

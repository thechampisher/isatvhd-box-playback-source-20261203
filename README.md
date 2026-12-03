# ISATVHD BOX Playback Source

Android HLS playback implementation reference for porting to the Test Player Worker.

## Source files

- `HlsQueue.java`: HLS playlist parsing, segment queue, TS downloads,
  retry behavior, local manifest server and cleanup.
- `MainActivity.java`: playback lifecycle and queue integration.
- `hls.min.js`: HLS.js playback library.
- `AndroidManifest.xml`: Android application configuration.
- `res/`: related Android resources.

## Playback rules to preserve in the Worker port

1. Use the original source URL to refresh the playlist after a download failure.
2. Follow HTTP redirects when resolving the original source URL.
3. After a successful segment download, immediately process the next segment
   from the already fetched playlist.
4. On failure, wait 3 seconds, then restart from the original source URL.
5. Preserve media sequence ordering and prevent duplicate downloads.
6. Keep downloaded future segments; do not impose a 2/10-item queue cap on them.
7. Retain at most 10 old segments behind the latest segment requested by HLS.js.
8. Enforce the 13-second source segment duration limit.
9. Clean temporary TS and manifest files when playback stops or changes.
10. Preserve the Test Player Worker's existing API integration and inspect its
    channel-list caching before changing request behavior.
11. Do not introduce Xtream authentication or modify Member Panel / D1 data.

The 10-segment cleanup position in this Android source is based on HLS.js
segment requests, not a native decoded-playback position callback.

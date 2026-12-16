# E16V Cast playback checks

On December 16, 2026, a Moto g86 Power 5G sent generated clips to the confirmed E16V through the Default Media Receiver. A separate, permanently signed Android harness ran the app’s Cast backend, planner, relay and conversion code. The installed test app had a different signing certificate and was left intact.

The clips were 26-second, 24 fps MKVs with moving test patterns and silent audio. Main10 and HDR10 used 5.1 E-AC-3. The high-bitrate case used 1080p AVC at approximately 32 Mbps. The compatible AVC control used stereo AAC. The surround control used AVC with 5.1 E-AC-3. A local Xtream-style test endpoint served a generated sliding HLS playlist with MPEG-TS segments. The harness started each movie at 2 seconds, paused, resumed and sought to 17 seconds.

The log excerpts below show the Cast SDK's reported playback state. The app waits for 1.5 seconds of position movement before clearing its startup indicator. Position is in milliseconds. Video means hardware AVC conversion at up to 720p, Audio means original video with stereo AAC conversion, and null means no conversion. Local files still use the relay.

## Limits

- The sender can observe TV position and buffering. Picture quality, color accuracy, audible audio and lip sync require separate checks.
- The test did not cover Dolby Vision, actual provider URLs, the full player UI, extended playback, or a physical DLNA device.
- The phone encoded 1080p faster than real time in short local tests. The default encoder signalled AVC level 5.1, which this receiver rejected. With level 4.1 the receiver fetched both tracks, but the 1080p output exceeded the bitrate target and buffered. The tested fallback therefore caps converted video at 720p and leaves copied video untouched.
- The phone reported a 30°C battery temperature and thermal status 0 during a spot check. USB power prevents estimating battery drain from this run.

## Filtered logcat excerpts

The times below run from the cast request to the first playing state with the startup indicator cleared. The live fixture rebuffered within a second and did not demonstrate sustained playback.

| Generated source | Confirmed start | Position after seek |
| --- | ---: | ---: |
| 1080p HEVC Main10 with 5.1 | 14.7 s | 19.15 s |
| 4K HEVC HDR10 with 5.1 | 11.0 s | 18.50 s |
| 1080p high-bitrate AVC | 10.1 s | 18.60 s |
| 1080p AVC with AAC | 8.1 s | 19.14 s |
| 1080p AVC with 5.1 | 15.1 s | 18.56 s |
| Generated live HLS | 5.4 s | N/A |

```text
12-16 20:18:48.383 I/CastLab ( 5466): Start main10
12-16 20:19:03.036 I/CastLab ( 5466): playing=true wait=false pos=3966 dur=26005 mode=Video
12-16 20:19:04.613 I/CastLab ( 5466): playing=false wait=false pos=5478 dur=26005 mode=Video
12-16 20:19:06.848 I/CastLab ( 5466): playing=true wait=false pos=17000 dur=26005 mode=Video
12-16 20:19:15.044 I/CastLab ( 5466): playing=true wait=false pos=19149 dur=26176 mode=Video
12-16 20:19:15.647 I/CastLab ( 5466): Start hdr
12-16 20:19:26.679 I/CastLab ( 5466): playing=true wait=false pos=4273 dur=26005 mode=Video
12-16 20:19:28.273 I/CastLab ( 5466): playing=false wait=false pos=5935 dur=26005 mode=Video
12-16 20:19:30.501 I/CastLab ( 5466): playing=true wait=false pos=17000 dur=26005 mode=Video
12-16 20:19:33.704 I/CastLab ( 5466): playing=true wait=false pos=18503 dur=26005 mode=Video
12-16 20:19:34.317 I/CastLab ( 5466): Start remux
12-16 20:19:44.388 I/CastLab ( 5466): playing=true wait=false pos=4532 dur=26021 mode=Video
12-16 20:19:45.985 I/CastLab ( 5466): playing=false wait=false pos=6072 dur=26021 mode=Video
12-16 20:19:48.208 I/CastLab ( 5466): playing=true wait=false pos=17000 dur=26021 mode=Video
12-16 20:19:54.401 I/CastLab ( 5466): playing=true wait=false pos=18595 dur=26202 mode=Video
12-16 20:19:55.014 I/CastLab ( 5466): Start avc
12-16 20:20:03.098 I/CastLab ( 5466): playing=true wait=false pos=4219 dur=26021 mode=null
12-16 20:20:04.839 I/CastLab ( 5466): playing=false wait=false pos=5886 dur=26021 mode=null
12-16 20:20:06.920 I/CastLab ( 5466): playing=true wait=false pos=17000 dur=26021 mode=null
12-16 20:20:11.114 I/CastLab ( 5466): playing=true wait=false pos=19136 dur=26021 mode=null
12-16 20:20:11.732 I/CastLab ( 5466): Start surround
12-16 20:20:26.852 I/CastLab ( 5466): playing=true wait=false pos=4447 dur=26005 mode=Audio
12-16 20:20:28.457 I/CastLab ( 5466): playing=false wait=false pos=5963 dur=26005 mode=Audio
12-16 20:20:30.679 I/CastLab ( 5466): playing=true wait=false pos=17000 dur=26005 mode=Audio
12-16 20:20:39.859 I/CastLab ( 5466): playing=true wait=false pos=18560 dur=26176 mode=Audio
12-16 20:20:40.471 I/CastLab ( 5466): Start live
12-16 20:20:44.068 I/CastLab ( 5466): playing=false wait=true pos=0 dur=0 mode=null
12-16 20:20:44.116 I/CastLab ( 5466): playing=false wait=true pos=55 dur=0 mode=null
12-16 20:20:45.373 I/CastLab ( 5466): playing=true wait=true pos=1918 dur=0 mode=null
12-16 20:20:45.887 I/CastLab ( 5466): playing=true wait=false pos=6720 dur=0 mode=null
12-16 20:20:46.416 I/CastLab ( 5466): playing=false wait=true pos=6720 dur=0 mode=null
```

# Nuvio + IPTV Mobile

## Highlights
- **Cast to TV:** a Cast button at the top of the player sends what you're watching to a Chromecast, Google TV or smart TV on your Wi-Fi, and to a Fire TV running a receiver app such as AirScreen or BubbleUPnP. The phone becomes the remote (play, pause, seek) and lets go of the stream while the TV plays, so providers that allow one connection still work. Downloads, torrents and sources that need special headers are passed through the phone. Live channels go to Chromecast in a format it can play. **Stop casting** carries on playing on the phone from the same spot
- **On Demand Tidy View:** one switch in On Demand Options turns your movies and series into a Nuvio-style page: Trending, Popular and Top Rated rows, every title sorted into Genres, and a Directors collection. Long-press a genre or director to hide it
- **Downloads:** save your provider's movies and episodes to the phone or a folder you choose and watch them offline. You see the file size first. Download from the ⋯ menu next to Play on a movie or series page, from a poster on Home, or by long-pressing a source (debrid sources included), and add a **Downloaded** row to Home
- **Pause and rewind live TV:** pause a channel and pick up where you left off, rewind to when you tuned in, and keep catch-up on the phone while it plays (Settings › Live TV › Watching, Off by default)
- **Skip commercials in recordings (BETA):** the phone can find the ad breaks in recordings made on it and show a **Skip commercial** button, or skip them for you
- **Live game panel:** while watching a live game, the player's **Game** button shows the live table, events, stats and line-ups. You can also turn on a goal pop-up
- **Channels from add-ons:** add an add-on's channel list (like Pengu Play or CNCVerse Bridge) as a Live TV playlist. Add-ons that have their own guide bring it with them
- **Group duplicate channels:** the same channel from several playlists shows as one row, and the other copies become its backups

## Live TV
- **Channel filters** from the guide's filter button: filter by language or hide channels with no listings. A small tag shows while a filter is on, and your choice is kept and synced with your TVs
- **Audio sync per channel** from the player's Audio › Audio delay, remembered for each channel
- **Live TV subtitles:** size and position for Live TV, and closed captions turned on automatically when a channel has them
- **Rename a playlist** by long-pressing its heading in the guide
- **Change a channel's number** and **copy a channel to another group** from its long-press menu
- **Check alternatives** in the guide tests a channel's other copies to see which ones work
- A channel that keeps freezing reloads once, then switches to a backup copy of the same channel
- **Adaptive Live TV Buffer** (opt-in): builds up more video ahead and eases off gently when it runs low
- **Catch-up format** for each playlist: Automatic, Always HLS or Always TS
- Add a guide from a file on your phone (.xml or .xml.gz)
- Backups & Game Channels is now **Channel Order**, with preferred groups added. Sports uses the same order
- Tablets get more Multiview layouts, and you can expand one pane and go back to all of them
- VPN: a new **Allow LAN access** switch for local add-ons and devices, playlist and guide updates now go through the VPN as well, and more older OpenVPN profiles can be imported

## TV Guide
- Guide search has a new **Shows in the guide** list with every airing of a show (past, on now and coming up)
- On catch-up channels you can replay past times even when nothing is listed, an hour at a time
- Better guide matching: names with a frame rate ("BBC One FHD 50FPS"), names in tiny letters or with emoji in front, and matches kept within the right country. If a channel's logo is broken, its other logo is shown

## Recordings
- **Recordings row on Home:** add your finished recordings as a Home row
- **Keyword recording:** record every upcoming show on a channel whose title contains a word or phrase, like "college football" on ESPN
- **Rename** a finished recording from its long-press menu
- **Recording optimization** (Off by default): shrinks finished recordings to HEVC to save space
- **Keep forever**, **Delete recordings after** a number of days, and **Move** recordings to another place
- **Save to any folder:** record to external storage or a folder you choose
- **Save for offline:** download a recording from your network folder to the phone
- Recordings are grouped into a folder per show, including ones with an extra part in the title ("South Park - City Endings"), and missing descriptions are filled in

## Sports
- **Channel checks:** Sports can check a game's channels, put working ones first, and show quality badges (4K/FHD/HD/SD, plus 50/60 fps). **Recheck** tries again on the ones that failed
- A game's channel list is now compact rows with quality badges and the playlist name on each row
- **Find Channels** (Fix channel › Find Channels) searches your playlist and guide for one game
- **Watch live channel** after a game is marked Final, for when the broadcast runs into overtime
- **Players:** team rosters and player profiles, plus the top players of each game
- Possession icons and a clock in Sports
- For each league, choose scheduled events, TV guide listings or both, and hide guide titles you don't want, like radio shows
- An event listed under different names now shows as one card
- Game info now shows on add-on streams and on channels with no guide

## On Demand
- **On Demand Options:** play straight from your provider or choose from all sources, and choose where On Demand search looks (your addons, Live TV channels, your provider)
- **Artwork:** choose TMDB, your addons or your provider's own pictures
- **Shuffle** sort
- Optional clean-up of movie and series group names, using your Channel Name Cleanup words
- Adult titles stay in a PIN-locked Adult folder in Tidy View. Entering the PIN once unlocks adult content on the whole On Demand page

## Calendar
- Calendar now finds your shows' airings in the guide, and movies can be followed with the bell too
- Plan a recording or reminder before a show is in your guide, and it's set up once it's listed
- **Your Country** for Airing Today and movie release dates

## Settings and sync
- **Watch Stats** (Settings › Account, off by default): see what you've watched today, this week and in total, for each profile
- Setup Sync now restores your settings and seek previews on a new phone, while choices that depend on the device (Include 4K, buffer and cache sizes, brightness) stay on each phone
- **Adaptive Movie & Episode Buffer (Experimental)** for movies and episodes
- Start-Up Reports can be shared as a text file, so they're easy to attach on Discord

## Faster and lighter
- Lower memory use for subtitles on phones with little memory
- On big playlists, automatic guide matching no longer reads the whole guide at once

## Fixed
- A Live TV channel that was still connecting no longer starts playing after you've switched to another one
- Playback keeps its place when the player retries another format or the VPN reconnects
- Some providers' broken HLS streams now play
- HD channels with the wrong picture shape are shown correctly
- Stalker portals with huge channel lists load in full
- Recordings of some HLS channels are saved as video instead of an empty file
- Catch-up no longer gets stuck on the slower link kind after one failed replay
- Channels no longer get another country's guide (like AT TV1 getting Bulgaria's TV1)
- Changing Sports settings on the phone no longer resets Sports settings that only the TV has

## Special thanks
- [@ghbarker](https://github.com/ghbarker) (bArKEr)
- Our Discord mods, for keeping the server running and helping everyone out
- Pengu, for helping get Pengu Play's Live TV channels and guide working well with Nuvio + IPTV
- HypoLuxa for suggesting commercial skipping, and [Comskip](https://github.com/erikkaashoek/Comskip) for the detector behind it

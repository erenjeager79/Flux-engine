# Phone test

One page, about downloads you already want. **Nothing here needs the same file twice, except the optional comparison.**

## 1. Install

1. Finish or note your unfinished Flux downloads. **Removing Flux deletes the private ones.**
2. On the GitHub build page, download `FLUX-APK`, unzip it and open the APK.
3. If Android says the app was not installed or conflicts with another package, the signature differs. Remove the old Flux, then install. To avoid this in future, follow `SIGNING.md` once.
4. Open **Settings → Apps → FLUX Stability**, the name of the app on the phone. The version must be **0.9.0**. Allow notifications when Flux asks.

## 2. Normal use

Choose one large file you want to keep, and leave the connection settings on Auto.

**Mobile data:** if Wi-Fi drops while mobile data is on, the download continues over mobile data. Turn mobile data off first unless you want that.

| Do this | Expected |
|---|---|
| Start, then turn the screen off for 10 minutes | The size keeps growing |
| With mobile data off, turn Wi-Fi off for 1 minute, then on | It shows "Waiting for network", then continues without restarting |
| The same with a file whose speed log says "no strong ETag" | It continues from the same size, and the speed log shows the retry |
| Tap **Change connections** during a file over 256 MB and choose 16 | The button shows 16 and the download continues. If the server allows fewer, fewer are used |
| Choose **Auto** there again | Flux decides again |
| Close and reopen the Flux screen | "Average since start" still covers the whole download |
| Pause for 1 minute, then resume | It continues from the same size |
| Swipe Flux away from recents | The notification stays and the download continues |
| When it finishes, open the file | It opens. For a video, also jump near the end. For an archive, use the archive app's test function |

**New in 0.9.0:**

| Do this | Expected |
|---|---|
| Download a large file whose speed log says "no strong ETag" | It now uses several connections. If a message says the server sent different data, send me the speed log |
| Download from the same server again, on Auto | It starts with more connections than the first time |
| **Uses your data plan:** with Wi-Fi and mobile data on, tick "Use mobile data together with Wi-Fi" during a file over 64 MB | The speed log shows how much came over mobile data |
| Turn Wi-Fi off during that | The download continues |

If the link expires, open the site again, copy the new link and choose **New link** on the unfinished download. Flux continues only if it is the same file.

## 3. What to send back

- After the download, tap **Copy speed log** and paste the text into a message. It contains no links or file names. It now also shows why requests were repeated and how long the phone slept.
- The finished size.
- Which row above failed, if any.

## 4. Optional: compare with 1DM+

- **Data use:** 10 × the file size. A 1 GB file uses about 10 GB.
- Use the same phone, server, network and place, and close other downloads.
- Run 5 pairs. Alternate the order: Flux first, then 1DM+ first.
- Time each run from tapping Start until the finished file can be opened.
- Note the connection count that 1DM+ uses.
- With fewer than 5 pairs, or mixed results, there is no winner.

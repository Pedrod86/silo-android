# OmniPlay Media privacy policy

Last updated: 2 January 2027

OmniPlay Media is an Android phone and Android TV app that plays media from servers you connect it to. It is made by Pedrod86. This policy covers the app itself.

## In short

- OmniPlay Media has no ads and no advertising or analytics trackers.
- The developer runs no account system for the app and does not receive your sign-in details, library or viewing history through it.
- The app talks to the servers you add, and to the services listed below when you use features that need them.

## What the app keeps on your device

- The addresses of the servers you add, and the sign-in tokens they return.
- Usernames and passwords for network folders, if you add them. In the GitHub copy, also your VPN sign-in and VPN files. These are encrypted with a key held in your device's Android Keystore.
- Your settings, search history, downloads and recently watched channels.

Android's cloud backup is switched off for the app. Uninstalling the app removes its private data. Videos and books you downloaded to shared storage stay until you delete them.

## What the app sends, and to whom

**Your own servers** (Silo, Emby, Jellyfin, Plex, Tofa, network folders, live TV providers). The app sends your sign-in details, what you play, your playback position, and device and app details such as the model and app version. Whoever runs a server decides what it keeps, so ask them about their policy. Some servers use plain HTTP, which is not encrypted; use HTTPS when your server offers it.

**Other services.** These receive your IP address, as any website does, plus what is listed here:

| Service | When | What it receives |
|---|---|---|
| Plex (plex.tv) and Tofa (api.tofa.tv) | You sign in to them | Your sign-in |
| YouTube (Google) | You play a YouTube video. In the GitHub copy, also when a title's theme music comes from YouTube | The video requested, and what YouTube's own player collects |
| ThemerrDB (GitHub copy only) | The app looks up a title's theme music | The title's ID |
| The Movie Database, TVmaze, Apple iTunes Search | The app looks up posters and details | The title being looked up |
| DiceBear | The app shows a built-in profile picture | The picture's preset name |
| ipify (GitHub copy only) | You open the VPN page, which shows the address websites see | Nothing else |
| GitHub | Copies installed from GitHub check for updates. Copies from Google Play do not. | Nothing else |
| Google Cast | You cast to a device | What is being cast |

These services have their own privacy policies, including [Google's](https://policies.google.com/privacy), which covers YouTube.

## Microphone

On Android TV, voice search uses the device's speech recognition service, which listens only while voice search is open. OmniPlay Media does not store recordings. The speech service's own privacy policy applies.

## VPN

The Google Play copy has no VPN. In the copy from GitHub, if you add a VPN server, your device's traffic goes through that server while you are connected. The developer does not see or log this traffic through the app. Your VPN provider's policy applies.

## Children

OmniPlay Media is not aimed at children under 13.

## Deleting your data

Sign out or remove a server in the app, clear the app's data in Android settings, or uninstall it. To delete data held by a server, contact whoever runs it.

## Changes and contact

Changes to this policy appear on this page with a new date. Questions: [open an issue](https://github.com/Pedrod86/silo-android/issues), or use the developer email shown on the app's Google Play page.

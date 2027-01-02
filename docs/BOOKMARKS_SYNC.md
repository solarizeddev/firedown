# Bookmark sync

Bookmarks travel through the **backup place** the user chose for downloads (a
folder, a WebDAV server or an S3 bucket). No Firedown server is involved. Until
1.2.17 one encrypted document per account lay on `api.firedown.app`; that client
is gone, and nothing was carried over: every phone had its own copy already.

## Where

```
<place>/Firedown Backup/<account>/bookmarks/<device id>.bookmarks
```

- One file per phone, holding everything that phone knows. A phone writes only
  its own, so there is nothing to overwrite and no conflict to retry, also when
  another app syncs the folder hours later.
- `<account>` and the key come from the recovery code (`SyncIdentity`), the same
  code as the downloads backup. Two phones share bookmarks when they use the
  same code AND the same place.
- `<device id>` is random, kept in `backup_local` (not in Auto Backup, or a
  restored phone would write the other phone's file).
- The file is `BookmarkBlob` (gzip, AES-256-GCM) around `BookmarkDoc` JSON:
  live bookmarks and deletions. Pictures that are `data:` URLs stay out.

## One pass (`SyncEngine.run`)

1. Read every file. One that is listed and cannot be read fails the pass; one
   that does not open (half uploaded, another key, too large) is left alone.
2. Merge with the phone's rows (`Merge`: per address the newest action wins, a
   deletion wins a tie) and apply what changed. This runs on the lane all
   bookmark writes run on, so no edit gets lost in between.
3. Write our own file when it no longer says the same, or is over 60 days old.

Passes run 8 s after a change and every 6 h (`SyncScheduler`), one at a time.

## Forgetting

- A deletion is forgotten after two years, and only when no file still lists the
  address as a bookmark. So a phone that was off for a year, or that has no file
  in the place, does not bring deleted bookmarks back.
- A reinstall is a new device id. The old file is deleted after two years, in a
  pass that read our own file back and found it current. A phone in use never
  looks that old (the 60-day rewrite).
- While one file does not open, nothing is forgotten and no file is deleted: it
  may list anything.

## Rows

`webbookmark` carries `updated_at`, `deleted`, `deleted_at`. With sync on a
delete marks the row, with sync off it removes it. Identity is the normalized
address (`bookmarkIdFor`), so changing an address is a delete and an add.

## Tests

`SyncEngineTest` (phones sharing one place, random runs included), `MergeTest`,
`CryptoTest` (the derivation is pinned: a change there would rename every
account's directory), and the bookmark checks in the WebDAV and S3 harnesses.

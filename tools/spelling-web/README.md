# Spelling files and tests of the web app

The design is in docs/spellcheck.md, "Web". The worker itself is in `app/web-spelling/`. Run everything from `hiki/`.

**Package** the engine and the languages for the server (never into git; needs `brotli` and `gzip`):

    node tools/spelling-web/package.mjs --from <a version made by tools/spelling> --out build/spelling-web

`:server:releaseArchiveLinuxX64` packs `build/spelling-web` as `web/spelling` (another place:
`-Phiki.release.spellingDir=…`), and warns if it is missing. For a server you run yourself, copy it to `spelling/` in
`HIKI_WEB_DIR`.

**Tests**

    node --test tools/spelling-web/spelling.test.mjs            # the logic, with a fake engine
    node tools/spelling-web/package.mjs … --languages de,en --out build/spelling-test
    python3 tools/spelling-web/browser_test.py build/spelling-test chromium webkit   # the real engine, headless

`SPELLING_TEST_OLD=<another directory>`, packaged from an earlier version with another engine, also tests the update from
that one. `SPELLING_TEST_PORT` changes the port. The test server's `--rate <KB/s>` slows the downloads.

**On an iPad**

    node tools/spelling-web/test-server.mjs --spelling build/spelling-test --https

Open the printed `https://` address on the iPad in the same network. Storage, hashing and service workers need https;
the server makes a certificate for this computer's addresses, valid for 90 days, so Safari warns first: "Show Details" →
"visit this website". If the page then says "offline: not available", Safari doesn't accept the certificate for service
workers: send `build/spelling-test-certificate/certificate.pem` to the iPad, install it (Settings → General → VPN &
Device Management) and switch it on under General → About → Certificate Trust Settings. Remove it after the test, and
never send `key.pem`. The certificate is made anew at every start. On this computer: without `--https`, at
`http://localhost:18820/`.

The page downloads a language, shows load times and the engine's memory, and says after reopening what was still stored.

# DiPlay next release notes

Changes through DiPlay 0.2.22 are documented in [0.2.22 release notes](RELEASE-NOTES-0.2.22.md). Measured checks are in [VALIDATION.md](VALIDATION.md). Device acceptance and remaining failure families are tracked in [connection reliability validation](CONNECTION_RELIABILITY.md).

- Add French. Choose it in **Settings → Language**; on Android 13+ it also appears in Android's per-app language settings. The website is not translated yet.
- Add Brazilian Portuguese. Choose it in **Settings → Language**; on Android 13+ it also appears in Android's per-app language settings. The website is not translated yet.

## Wireless Bluetooth bootstrap

- Head units whose Bluetooth runs in a Goodocom module (seen on an Android 12 Allwinner unit, module firmware `GBTS_AG440`) can now start wireless CarPlay. Their vendor framework sends only the phone's address to the module, which then looks for a serial service the iPhone does not have and drops the socket. DiPlay now asks the module for the iPhone's iAP2 service first, when the module's control terminal and data socket are present. Verified on the unit by an iAP2 detect-sequence echo; other module firmware is untested.

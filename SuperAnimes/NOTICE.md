SuperAnimes / AnimesTVS

API and stream parsing adapted from src/superanimes in:
https://github.com/brunosoares9/nuvio-fontes-ptbr-plugin
Source revision: e4a2c5f697604f65630e4ddd1d41b52b1f6d00be
Upstream authors: nathanael540 and brunosoares9.
Upstream license: GPL-3.0-only; the unmodified GPL version 3 text is retained
in this module's LICENSE. The repository root separately carries AGPL version 3.

The provider preserves source titles, separate arcs and absolute numbers.
TMDB loading accepts exact title/alternative-title and year matches, and joins
confirmed title/year audio counterparts. It does not guess season/arc mappings.

Resolution directories checked with ffprobe on 2026-12-03:
fullhd/583760.mp4: 1920x1080; hd3/578365.mp4: 1280x720;
hd2/47977.mp4: 1280x720 (all under CDN /legendados/).
iphoneb/18020.mp4 measured 480x360, differing from upstream measurements,
so iphoneb is left unknown, as are mixed/server directory names.

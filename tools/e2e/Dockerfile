# Test browser for Lumaframe: Playwright + Google Chrome (Widevine, H.264/AAC), Xvfb for headed mode.
FROM mcr.microsoft.com/playwright@sha256:02810c978d5396bf382ab6015c25ad6bed9e39f4a41c5b9c829e9fea439274e2
RUN apt-get update \
 && apt-get install -y --no-install-recommends wget gnupg ca-certificates xvfb xauth \
 && wget -q -O /tmp/chrome.deb https://dl.google.com/linux/direct/google-chrome-stable_current_amd64.deb \
 && apt-get install -y --no-install-recommends /tmp/chrome.deb \
 && rm -f /tmp/chrome.deb && rm -rf /var/lib/apt/lists/*

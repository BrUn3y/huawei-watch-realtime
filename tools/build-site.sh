#!/bin/sh
set -eu

cd "$(dirname "$0")/.."
mkdir -p build/site
cp -R site/. build/site/
cp public/live.html public/live-environment.js public/live-preview.js \
  public/live-video-filter.js public/live-video-filter.css build/site/

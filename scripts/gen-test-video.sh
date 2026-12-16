#!/usr/bin/env bash
# Regenerates the H.264 test pattern streamed by rustauto-desk.
# 800x480 @ 30 fps (what Google's Desktop Head Unit 2.0 advertises by
# default), 10 s, Constrained Baseline, no B-frames, an IDR every second, and
# SPS/PPS repeated before every IDR so the clip can be looped, and one slice
# per frame (no sliced threads) so each access unit is a single slice NAL.
# The pattern shows a seconds counter, so latency can be eyeballed.
set -euo pipefail
cd "$(dirname "$0")/.."
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i testsrc=size=800x480:rate=30 -t 10 \
  -c:v libx264 -profile:v baseline -level 3.1 -pix_fmt yuv420p \
  -bf 0 -g 30 -keyint_min 30 -sc_threshold 0 -tune zerolatency \
  -b:v 600k -maxrate 800k -bufsize 400k \
  -x264-params repeat-headers=1:aud=0:sliced-threads=0:threads=1 \
  -f h264 crates/aap-desk/assets/testpattern-800x480-30fps.h264

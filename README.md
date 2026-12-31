# my-cutter 無損剪輯（Android）

不重新編碼的影片剪輯工具：只做 stream copy（`MediaExtractor` → `MediaMuxer`），畫質零損失、速度極快。

## 功能
- 選擇影片，顯示軌道資訊與關鍵幀數量
- 預覽、拖曳（Android 8+ 精準到幀）、逐幀或逐秒移動、時間軸雙指縮放、跳到上/下一個關鍵幀
- 可從其他 app「分享」影片進來
- 設定起點（自動對齊關鍵幀）與終點，可加入多個片段、修改與調整順序，依序合併
- 輸出同編碼、同容器（MP4 → MP4、WebM → WebM），存到 `Movies/MyCutter`
- 瘦身：剪掉不要的片段，並移除多餘音軌、字幕軌與 metadata（含 GPS）
- 背景匯出，可隨時取消；直接寫入目的地，不需額外暫存空間
- 自動存草稿：關掉 app 或換影片後可接續（保留最近 10 支影片）
- 匯出前可試播選取範圍，或依序試播所有片段
- 匯出後可直接播放或分享，並顯示原檔 / 輸出大小與節省比例

## 限制
- 起點必須是關鍵幀，所以不是逐幀精準；終點可在任意幀。
- 輸出容器只支援 MP4 / WebM（Android `MediaMuxer` 的限制）；MKV 等來源會改存成 MP4 或 WebM，編碼不支援的影片或音軌會在載入時標示。
- 編碼需為 MediaMuxer 支援者（H.264、HEVC、VP8/9、AV1 視系統版本而定）。
- 真正的「同編碼再壓縮」會有損，目前未提供。
- 終點附近若有 B-frame，片尾可能多出幾幀，以免少掉該保留的畫面。
- minSdk 24（Android 7.0）。

## 建置
推上 GitHub 會自動跑 Actions：版號為 `1.0.<run 編號>`，產出 `my-cutter-v<版號>.apk`，並建立同名 tag 的 Release（`v<版號>`），可在 Releases 頁面下載。沒有設定簽章 secrets（`KEYSTORE_BASE64` 等）時建置會直接失敗。

CI 會先跑測試，通過才發佈；Releases 保留最近 3 個版本，只改 `.md` 不會發新版。

本機測試與建置：
```
./test.sh         # 在 JVM 上測試剪輯核心，不需要手機
./build.sh        # 產出 dist/my-cutter-v<版號>.apk（簽章用本機 debug keystore）
```
需要 JDK 8+ 與 aapt、dx、apksigner、zipalign、API 23 android.jar
（Debian/Ubuntu：`apt install aapt apksigner zipalign libandroid-23-java android-sdk-build-tools dalvik-exchange`）。

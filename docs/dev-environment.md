# 開発環境の再現手順

PCが単一障害点にならないよう、環境をゼロから再構築できる形にしておく。
構成の全体像は [architecture.md](architecture.md)。
Androidエミュレータ／シミュレータテストは
[android-simulator-tests.md](android-simulator-tests.md)。

## 役割分担

| 環境 | 役割 | 入れるもの | 入れないもの |
|---|---|---|---|
| PC（ideapad Ubuntu、専用ユーザー） | ビルド・シミュレータ・実機配置 | JDK 17、Android SDK、Connect IQ SDK、Xvfb | — |
| Pixel Termux | git / gh 操作の予備 | git、gh | Garmin SDK等の重いツール |
| GitHub Actions | Android・protocol・スクリプトのCI | — | APIキー、署名鍵（登録しない） |

## 必要なものと配置

すべてホーム配下、sudoなしで置く。

| もの | 版・入手 | 配置 |
|---|---|---|
| JDK | Temurin 17 | `~/opt/jdk17` |
| Android SDK | cmdline-tools、platform/build-toolsはGradle要求に合わせる | `~/opt/android-sdk`（`ANDROID_HOME`） |
| Gradle | Wrapper 8.9（リポジトリ同梱、別途導入不要） | `android/gradlew` |
| Connect IQ SDK | 8.4.0系。zipは公開ダウンロード | `~/opt/connectiq-sdk` |
| instinct2xデバイス定義 | SDK Manager（Garminログイン必須） | `~/.Garmin/ConnectIQ/Devices/instinct2x` |
| Xvfb | apt取得不可ならユーザースペース展開 | PATHまたは`~/opt/xvfb-debs` |
| 互換ライブラリ | シミュレータ用WebKit2GTK旧版 | `~/opt/ciq-compat-libs` |

## 秘密情報（値はどこにも書かない）

| もの | 置き場所 | 紛失時 |
|---|---|---|
| Google Routes APIキー | GitHub Secret `GOOGLE_ROUTES_API_KEY`（正本）＋PCの `android/secrets.properties`（gitignore、権限600） | Google Cloudで再発行し、SecretとPC側を更新。旧キーは無効化 |
| 自動リルート専用APIキー（ADR-0008） | GitHub Secret `GOOGLE_REROUTE_API_KEY`（任意）＋PCの `android/secrets.properties` の同名項目。Routes APIのみ・日次上限・アラート付きの専用キー | Google Cloudで再発行し、SecretとPC側を更新してルートを再共有。未設定なら通常キーへフォールバック（#146、配布前に分離を検討） |
| 時計署名鍵 | `watch/developer_key.der`（gitignore） | 再生成可。ただし同じアプリとして更新できるかは要確認 |
| Android署名 | 現状debug署名。release署名は#27で判断 | — |

APIキーの正本はGitHub Secret。キー入りAPKは手動実行ワークフロー
`build-apk` で生成し、artifact（保持7日）として受け取る。PR CIには
注入しない。artifactはキー入りなので公開Releaseに添付しない。
時計署名鍵のバックアップ先は未決定。決めたらここに書く。
チャット・Issue・コミットに値を貼らない。

## 再構築手順

1. リポジトリをcloneし、`tools/dev-doctor.sh` を実行して不足を見る。
2. JDK 17とAndroid SDKを `~/opt` 配下へ置き、`JAVA_HOME` と
   `ANDROID_HOME` を通す。
3. Connect IQ SDKを `~/opt/connectiq-sdk` へ展開し、SDK Managerで
   instinct2xデバイス定義を取得する（Garminログインは本人のみ）。
4. `android/secrets.properties.example` から
   `android/secrets.properties` を作り、自分のAPIキーを入れる。
   キーはRoutes API限定・日次上限・アラート付きにする。
5. 時計署名鍵がなければ `watch/README.md` の手順で生成する。
6. 検証:
   - `cd android && ./gradlew testDebugUnitTest lintDebug assembleDebug`
   - `watch/run-tests-headless.sh`（シミュレータでRun No Evil全件）
   - `tools/dev-doctor.sh` が `ready for a full build` を出す

## 日常の流れ

- Issue → `issue-<番号>-<説明>` ブランチ → PR。マージ可否は
  段階別マージ方針（文書・純粋ロジックはCI後、Android画面・権限は
  Pixel確認後、時計描画・判定はシミュレータ後、BLE・ACK・FIT保存・
  PersistedContent・ネイティブ起動は実機後）。
- 確認待ちPRが複数ある時は統合ブランチで一度だけテストし、
  合格後に個別PRを順にマージする（統合ブランチ自体はマージしない）。
- 実機配置は `watch/deploy-route.sh`（SHA-256照合付き）を使う。
  古い `/tmp/route.prg` を掴まない。
- PCに接続できない時はPixelでgit/ghだけ進め、ビルドとシミュレータは
  PC復帰後にまとめる。

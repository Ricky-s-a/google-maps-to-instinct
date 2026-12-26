# インフラ構成と可用性

現行 `main` の構成。A案（PR #52）・B案（PR #55）は未マージの候補で、
末尾に区別して書く。公開・販売時の方針は
[release-and-policy.md](release-and-policy.md) を、
主要な判断の理由と代償は [adr/](adr/README.md) を参照。

## 実行時構成

![実行時構成図](architecture-runtime.svg)

<details><summary>Mermaidソース</summary>

```mermaid
flowchart LR
    subgraph Phone["Pixel（Android）"]
        GM["Google Maps<br/>共有Intent"]
        APP["Maps to Instinct<br/>Androidアプリ"]
        GCM["Garmin Connect Mobile<br/>Connect IQ Mobile SDK"]
    end
    subgraph Cloud["外部サービス"]
        ROUTES["Google Routes API<br/>経路計算"]
        OVERPASS["OpenStreetMap Overpass<br/>道路下敷き"]
    end
    subgraph Watch["Instinct 2X"]
        WAPP["Connect IQアプリ<br/>自作地図・記録"]
        GPS["GPS / コンパス"]
    end
    GM -->|"目的地URL/テキスト"| APP
    APP -->|"現在地＋目的地"| ROUTES
    ROUTES -->|"ポリライン・距離"| APP
    APP -->|"周辺道路クエリ"| OVERPASS
    OVERPASS -->|"道路ジオメトリ"| APP
    APP -->|"protocol v3 チャンク<br/>480 int × N"| GCM
    GCM -->|"BLE"| WAPP
    WAPP -.->|"ACK（届かないことがある）"| GCM
    GPS --> WAPP
    WAPP -->|"FIT記録"| GCM
```

</details>

要点:

- サーバーを持たない。計算はスマホ、表示と記録は時計、外部依存は
  Routes API と Overpass の2つだけ。
- スマホ→時計は Connect IQ のメッセージング（BLE）。ACK は
  Garmin Connect Mobile の都合で届かないことがあるため、成功判定は
  「全チャンクをメールボックスへ渡せたこと」で、時計表示は未確認と
  明示する（#61）。
- 経路と道路は時計のApplication Storageに永続化され、再起動後に復元される（#70）。
  復元で記録は自動開始しない。送信時刻（#64）から30分超・不明の経路は
  OLD ROUTE表示で自動記録せず、手動開始のみ。新しい経路は従来通り自動開始。
  記録中終了時はスナップショットからセッションを引き継いで再開・保存できる。

## 開発・CI構成

![開発・CI構成図](architecture-dev.svg)

<details><summary>Mermaidソース</summary>

```mermaid
flowchart LR
    subgraph Dev["開発環境"]
        PC["PC（ideapad Ubuntu）<br/>JDK17 / Android SDK<br/>Connect IQ SDK / シミュレータ<br/>APIキー・署名鍵"]
        PIXEL["Pixel Termux<br/>git / gh のみ<br/>重いツールは入れない"]
    end
    GH["GitHub<br/>Issue / PR / Actions CI"]
    subgraph CI["GitHub Actions"]
        PROTO["protocol golden<br/>ShellCheck"]
        ANDROID["Androidテスト・lint<br/>APKビルド（キーなし）"]
    end
    PHONE["Pixel実機<br/>APKインストール"]
    WATCH["Instinct 2X実機<br/>.prgサイドロード"]
    PC -->|"push / PR"| GH
    PIXEL -->|"push / PR"| GH
    GH --> PROTO
    GH --> ANDROID
    PC -->|"APIキー入りAPK"| PHONE
    PC -->|"deploy-route.sh<br/>SHA-256照合"| WATCH
```

</details>

- CI は Android と protocol・スクリプトだけを検証する。Monkey C は
  SDK・デバイス定義・署名鍵がローカル前提のため CI でコンパイル
  されない。時計側の検証は PC のシミュレータが唯一の経路。
- 開発環境の再現手順は [dev-environment.md](dev-environment.md)。

## 依存一覧

| 依存 | 用途 | 停止・障害時の影響 | 代替 |
|---|---|---|---|
| Google Routes API | 経路計算 | 経路が引けない。共有は失敗表示 | OSRM/Valhalla等（#68で判断） |
| Overpass（公開サーバー） | 道路下敷き | 道路なしで経路だけ送信（縮退済み） | 自前ホスト、候補サーバー切替 |
| Garmin Connect Mobile | BLE転送・記録同期 | 転送できない。ACKも不達になり得る | なし（プラットフォーム依存） |
| Connect IQ SDK | 時計ビルド | 時計側を更新できない | なし |
| GitHub Actions | CI | マージ前検証が止まる | ローカルテスト |
| PC（単一マシン） | ビルド・署名・APIキー保管 | 実機向け成果物を作れない | 再構築手順（#89） |

## 可用性分析

個人利用としての目標は「使いたい時に、失敗しても理由が分かり、
再共有で回復できること」。常時稼働の保証は置かない。

### 単一障害点と対策状況

| 単一障害点 | 現状 | 対策 |
|---|---|---|
| PC 1台にSDK・鍵が集中 | PC停止で時計ビルド不可（2026-12-25に実際に発生）。APIキーはGitHub Secret化し、キー入りAPKはCI手動実行で生成可能（#92） | 再構築手順と診断スクリプト（#89）。時計署名鍵のバックアップ先は要判断 |
| APIキーがAPK内蔵 | 抽出されると第三者に使われ得る | キー制限・日次上限・アラート設定済み前提。配布時は方式変更（#68） |
| Overpass公開サーバー | タイムアウトで道路なしになる | 縮退動作あり。候補複数化済み。恒常対策は自前ホスト判断 |
| Garmin Connect Mobile のACK不達 | 成功表示と実表示が食い違い得る | 未確認と明示（#61）。チャンク欠落回復はPR #87 |
| 時計アプリの永続化 | Storage破損・容量超過で復元失敗があり得る | 2スロット＋チェックサム、失敗はNOT SAVED/NOT RESTORED表示（#70、実機確認待ち） |
| 署名鍵の紛失 | 同じアプリとして更新できなくなる | 保管場所の明文化とバックアップ（#89/#27） |

### 障害モードと縮退

- 位置精度が悪い／権限不足: 経路計算せず、理由と再試行・設定導線を出す。
- 目的地が曖昧: 推測せず失敗させる（fail-closed）。単一の店名・駅名・住所だけの共有はPlaces候補（名前・住所・距離・座標）をユーザーが確認してから送信する（#58、#105の候補確認を再利用）。同名候補・候補なし・キャンセルでは送信せず再共有を案内する。多経由地の名前だけの経由地は座標ピン共有を案内して失敗させる。
- Routes API エラー: 生のエラー本文を出さず、対処可能な文面に変換。
- Overpass 障害・遅延: 経路を先に送り（#65）、道路下敷きは並行取得して後追い更新（protocol v5、同一経路にだけマージ）で送る。取得失敗・後追い失敗でも経路表示は成功として明示し、古い経路への後追いは時計側で破棄する。
- 転送チャンク欠落: 任意チャンクから受信開始し、旧転送の遅延で
  新転送を壊さない（PR #87、実機確認待ち）。
- 記録 Save 失敗: 無言で戻らず、失敗表示と再試行・破棄を選べる
  （PR #83、実機確認待ち）。

### 公開・販売時に追加で必要になるもの

- Google Routes API の表示・保存に関する規約適合、または
  OSM系ルーティングへの切替（#68）。
- APIキーの配布方式（利用者キー／自前プロキシ／買い切り内蔵の
  リスク許容）と課金上限設計。
- 署名鍵の保管・バックアップ、ストア審査、LICENSE（#27/#71）。
- Overpass 公開サーバーの利用頻度制限への適合。

## 未マージ候補（A案・B案）

- A案（PR #52）: GPXコースを Garmin Connect へ渡し、ネイティブ
  アクティビティで開始する。
- B案（PR #55）: スマホ内ローカルHTTPサーバーから時計がコース
  （FIT/GPX）を取り込み、PersistedContent 経由でネイティブ起動する。
  外部サーバーは増えないが、BLE・取り込み・起動の実機挙動が
  未証明で、#72 の判定待ち。
- どちらを採用しても外部依存は Routes API と Overpass のまま。
  自作地図（現行）を残すかどうかで #63〜#65 の優先度が変わる。

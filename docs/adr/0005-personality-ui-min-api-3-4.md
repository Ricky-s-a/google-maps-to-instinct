# ADR-0005: Personality UIを部分採用し、minApiLevelを3.4.0にする

- 日付: 2026-12-26
- 状態: 置換（ADR-0009）

## 背景

時計UIは単一の自作描画で、WatchUiコンポーネントやレイアウトXMLを
使っていなかった。Garmin公式のConnect IQ System 6デザインシステム
Personality UIの部分採用をIssue #96で棚卸しした。

公式Confirmationは既定選択を指定できず、EnterがConfirmになるため、
誤操作で終了しないよう文言を反転させる必要があり、終了側の操作も
シミュレータで確認できなかった。そこでPersonalityセレクタを使った
自作のExit確認画面（既定Cancel、Up/Downで選択、Enterで決定、
Backで戻る）を採用した。

## 決定

- Personality UIは部分採用する。Exit確認画面から始め、
  残りの採用推奨部品（Toast、限定的なInput Hint、
  Iconography、Prompts）もIssue #96で実装した：
  完了Toast（ルート受信・Lap・Saved・Discardedのみ）、
  Enterヒント（overlay・パン・Press Start・プロンプト
  画面のみ、地図常時表示なし。この機種で定義がある
  hint_button位置は右上だけ）、B案コースstatusの
  Promptページ化（タイトルアイコンは
  check/warning、失敗診断はUp/Downページング、
  Backで地図へ戻りready状態は維持。レイアウトXMLの
  別ページはheap約4kB増でチャンク注入がOOMしたため、
  promptセレクタの配置・アイコンをRouteView描画で
  再現する形にした）
- 地図・ルート線・道路下敷きの描画は自作のままにする
  （Personality UIにその部品はない）
- Personality UIの利用条件に合わせ、`watch/manifest.xml` の
  `minApiLevel` を3.2.0から3.4.0へ上げる

## 理由

- 対象はInstinct 2Xのみ（APIレベル3.4）であり、対応機種は減らない
- 公式デザインシステムの定義はサブウィンドウ回避を含んでおり、
  自作座標調整の負担を減らせる

## 代償

- 古いファームウェアの実機で起動するかは実機確認が残る
- 画面ごとに自作描画とPersonality部品が混在する

## 再開・見直し条件

- 実機で起動・表示・ボタン操作の確認が取れたとき
  （Toastの表示時間・走行中のヒント視認性を含む）
- 対象機種を広げるとき（minApiLevelの再検討）

## 関連Issue

- #96（Personality UI部分採用の棚卸しとExit確認）

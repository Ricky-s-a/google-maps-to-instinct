# ADR-0005: Personality UIを部分採用し、minApiLevelを3.4.0にする

- 日付: 2026-12-26
- 状態: 採用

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
  Toast、限定的なInput Hint、Iconography等は候補として残す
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

- 実機で起動・表示・ボタン操作の確認が取れたとき（残項目の判断）
- 対象機種を広げるとき（minApiLevelの再検討）

## 関連Issue

- #96（Personality UI部分採用の棚卸しとExit確認）

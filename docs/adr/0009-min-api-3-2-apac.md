# ADR-0009: minApiLevelを3.2.0に戻し、APAC版実機で起動できるようにする

- 日付: 2026-12-27
- 状態: 採用

## 背景

ADR-0005でPersonality UI採用に合わせminApiLevelを3.2.0から
3.4.0へ上げた。2026-12-27の実機確認で、main f41b948から
ビルドしたroute.prgをInstinct 2X（Software Version 17.22）へ
sideloadしたところIQマークになり開けなかった。

Instinct 2XのWW版はSystem 6でCIQ 3.4系だが、日本向けAPAC版は
CIQが3.2.7止まりの可能性がある。Garminフォーラムでは
instinct2のAPAC版connectIqVersionが3.2.7、WW版が3.4.2と
報告されている。minApiLevel 3.4.0が実機CIQを上回ると、
時計はアプリを無効として扱う。

## 決定

- watch/manifest.xmlのminApiLevelを3.2.0に戻す
- Personality UIの部品（Exit確認、Toast、Enterヒント、
  Promptページ）は維持する。WatchUi.showToastはhasチェック
  済みで、CIQ 3.2実機では表示されないだけにする
- 3.3/3.4以降のAPIを使う場合はhasチェックで分岐し、
  minApiLevelを引き上げない

## 理由

- 対象実機で起動できることが、Personality UIの利用条件より優先する
- セレクタ由来の配置・アイコンはコンパイル時に解決されるため、
  minApiLevelを下げても表示は維持できる見込み

## 代償

- CIQ 3.2実機ではToastが表示されない
- Personalityセレクタ由来リソースが実機で問題にならないかは
  実機確認が残る

## 再開・見直し条件

- 修正版.prgの実機起動確認が取れたとき
- APAC版CIQが3.4系へ上がったことが確認できたとき

## 関連Issue

- #160（実機でIQマークになり開けない）
- #96（Personality UI部分採用）

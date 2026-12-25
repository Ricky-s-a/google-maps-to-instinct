# 試作オントロジー（型付き知識グラフ）

`docs/ontology.jsonl` は、このリポジトリの概念（モジュール・データ・
プロトコル・外部依存・テスト）と、その間の型付き関係を外部化した
試作の知識グラフです。横断調査（共有Intent → 目的地抽出 → Routes API
→ エンコード → チャンク分割 → BLE/Connect IQ → 時計側再構成・描画・
方位・記録）で、関係を推測してファイルを読み漁るコストを下げるのが
目的です（issue #75）。初版は main `8190b33` 時点の実コードと
open issue を読んで作成しました。

## 使い方

1. 調査の最初に、起点になりそうな語でオントロジーを引く。

   ```sh
   grep -n "DestinationExtractor" docs/ontology.jsonl
   grep -n "チャンク0" docs/ontology.jsonl
   ```

2. ヒットしたエンティティの `paths` と、そのエンティティに接続する
   関係（`from` / `to` のどちらかに名前が出る行）だけを辿り、
   関係するファイルだけを読む。
3. **オントロジーは地図であって真実ではありません。** 最終確認は
   必ず実コードで行うこと。グラフが古い・間違っている場合は、
   コードを正としてグラフを直す。
4. 関係を変える変更（モジュール追加・呼び出し関係の変更・
   プロトコル変更・罠の解消）では、**同じPRでオントロジーも
   更新する**。解消した罠は observations から消すか、解消済みと
   書き換える。
5. 秘密情報（APIキー等）は絶対に書かない。

## 形式

1行1レコードのJSONLです。

```json
{"type":"entity","name":"DestinationExtractor","entityType":"android-module","paths":["android/app/src/main/java/com/ricky/mapsinstinct/DestinationExtractor.kt"],"observations":["役割、不変条件、既知の罠、関連Issue番号"]}
{"type":"relation","from":"MainActivity","to":"DestinationExtractor","relationType":"calls"}
```

エンティティ名はコード上の識別子に寄せます。`paths` は実在する
リポジトリ内パスだけを書きます。

## 関係型の定義

関係型は次の8種のみに限定します（増やす場合はこの文書と
バリデータを同じPRで更新すること）。

- `calls`: `from` が `to` を呼び出す（関数呼び出し・メッセージ送信）
- `depends-on`: `from` が動作に `to` を必要とする（外部サービス・
  SDK・概念への依存）
- `produces`: `from` が `to` を生成・出力する
- `consumes`: `from` が `to` を入力として読む・使う
- `persisted-to`: `from` が `to` へ保存・永続化される
- `validated-by`: `from` の妥当性を `to` が検証する
- `tested-by`: `from` を `to` のテストが検証する
- `requires-device-test`: `from` の確認には `to`（実機）での
  テストが要る

## 検証

Python標準ライブラリのみで動くバリデータがあります。JSONL構文、
エンティティ名の一意性、関係の両端の実在、relationTypeが許可集合内
であること、`paths` の実在を検証し、失敗時は非ゼロ終了します。

```sh
python3 tools/validate_ontology.py
# 明示する場合は: python3 tools/validate_ontology.py docs/ontology.jsonl
```

CIへの組み込みは #66（PR #74）マージ後のフォローアップです。
それまではオントロジーを触るPRで手元実行してください。

## A/B評価

オントロジーが本当に調査コストを下げるか、実在の質問3つで測ります。
同じ質問を「オントロジーなし（コードだけ）」と「オントロジーあり
（先にグラフを引いてから関係ファイルだけ読む）」の2条件で解き、
次を記録します。

- 読んだファイル数
- 消費トークン（エージェントのusage表示）
- 正答かどうか（下記の要点に触れているか）

質問:

1. **目的地ずれの波及**: 共有URLから目的地がずれる場合、原因は
   どこで、どこまで波及するか。
   要点: `DestinationExtractor` の `@` フォールバックが表示中心を
   拾う（#56）。誤った座標のまま Routes API → 簡略化 → 送信 →
   時計表示まで進み、エラーにならない。短縮URL解決と店名のみ共有
   （#58）も同じ入口。
2. **チャンク0欠落**: チャンク0が欠けたら何が起きるか。
   要点: `RouteReceiver` は未知transferIdをチャンク0からしか
   開始せず後続を破棄する（#61）。スマホ側はACK必須でないため
   「スマホは成功、時計に何も出ない」になり得る。順序不同・重複
   自体はバッファと重複排除で吸収される。
3. **方位がコンパスに寄る条件**: 歩行中なのに方位がコンパスに
   寄るのはなぜか。
   要点: 仕様は `HeadingSource`（0.5m/s以上はGPS優先）だが、
   `RouteView.onSensor` がGPS方位有無を常にfalseで渡すため
   歩行中もコンパスが選ばれる（#62）。停止時のコンパス利用自体は
   仕様。

判断基準: 3問平均で、読んだファイル数またはトークンの削減が
**30%未満ならオントロジーは捨てる**（更新コストに見合わない）。
正答率が下がる場合も、削減率によらず見直すか捨てる。

# トップページの書体

トップページだけで使う書体です。[Google Fonts](https://github.com/google/fonts) の元データから、かなとトップページにある文字だけを取り出しています。入っていない文字は、端末の標準の書体で表示されます。

| ファイル | 元データ | 使う場所 |
|---|---|---|
| `manrope.woff2` | `ofl/manrope/Manrope[wght].ttf` | 本文の英数字 |
| `notosansjp.woff2` | `ofl/notosansjp/NotoSansJP[wght].ttf` | 本文の日本語 |
| `zenmarugothic.woff2` | `ofl/zenmarugothic/ZenMaruGothic-Bold.ttf` | 見出し |

トップページに新しい漢字を加えたら、`node site/build.mjs` でビルドし、書体ごとに次を実行してから、もう一度ビルドします。

```sh
uvx --from 'fonttools[woff]' pyftsubset <元データ> --text-file=build/site/index.html --unicodes=U+3000-30FF --layout-features=kern --flavor=woff2 --output-file=site/fonts/<ファイル>
```

ライセンスは SIL Open Font License 1.1 です（[OFL.txt](OFL.txt)）。

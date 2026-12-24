# echo-uml と irodori-cpu で同じ作業領域を使う。既存のユーザーファイルとは混在させない。
W=${ECHO_UML_HOME:-$HOME/.local/share/echo-uml}
[[ $W = /* && $W != *[[:space:]]* && $W != *,* ]] ||
  { echo "ECHO_UML_HOME には、空白やカンマのない絶対パスを指定してください" >&2; exit 1; }
if [[ -d $W && ! -f $W/.echo-uml && -n $(ls -A "$W") ]]; then
  echo "作業専用の空ディレクトリを指定してください: $W" >&2
  exit 1
fi
mkdir -p "$W"
touch "$W/.echo-uml"

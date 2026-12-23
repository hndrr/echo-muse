# echo-android と echo-uml が共通で使う、画面確認用の設定とサンプルデータ。
# 読み込む側で W（作業先）と device（起動中の端末への adb）を用意しておく。
APP=jp.nuits.echomuse

root() { device shell "su 0 sh -c '$1'"; }

# 画面の確認を妨げる表示を止める
prepare_screen() {
  device shell 'setprop persist.sys.timezone Asia/Tokyo
    settings put secure immersive_mode_confirmations confirmed
    for s in window_animation transition_animation animator_duration; do settings put global ${s}_scale 0; done
    settings put global hide_error_dialogs 1
    settings put system screen_off_timeout 86400000'
}

# gateway.py が天気予報のサンプルを返すときの証明書
forecast_cert() {
  [ -f "$W/forecast.crt" ] || openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -subj "/CN=Echo Muse forecast sample" \
    -addext subjectAltName=DNS:api.open-meteo.com -keyout "$W/forecast.key" -out "$W/forecast.crt" 2>/dev/null
}

weather() {
  case "$1" in
    sample | live | error) echo "$1" > "$W/weather"; echo "天気予報の応答: $1（アプリの「更新」で反映）" ;;
    *) echo "使い方: ${0##*/} weather sample|live|error" >&2; exit 1 ;;
  esac
}

event() { # タイトル 開始 終了 [追加の列...]
  local title=$1 start=$2 end=$3
  shift 3
  echo "content insert --uri content://com.android.calendar/events --bind calendar_id:i:\$id --bind title:s:'$title'" \
    "--bind dtstart:l:$(date -d "$start" +%s)000 ${end:+--bind dtend:l:$(date -d "$end" +%s)000}" \
    "--bind eventTimezone:s:${TZ_EVENT:-Asia/Tokyo} $*"
}

demo() { # [アカウントの数。省略時は1]
  local count=${1:-1} extra= i
  [[ $count == [1-9] ]] || { echo "アカウントの数は1〜9で指定してください" >&2; exit 2; }
  local files=/data/data/$APP/files owner tmp pairing token registered
  device shell pm path $APP >/dev/null || { echo "先に Echo Muse をインストールしてください" >&2; exit 1; }
  # 読み取りに失敗したときは、登録がないとみなさずに止める
  pairing=$(root "if [ -e $files/musegadget/pairing.json ]; then cat $files/musegadget/pairing.json; else echo none; fi") &&
    [ -n "$pairing" ] || { echo "登録情報を確認できないため中止しました" >&2; exit 1; }
  if [ "${pairing%$'\r'}" != none ] && ! echo "$pairing" | grep -q '"pairing_id":"demo"'; then
    echo "登録済みの Muse アカウントがあるため中止しました" >&2; exit 1
  fi
  # ペアリング前や解除後は、トークンだけが残っていることがある
  token=$(printf 'mgst_%042dA' 0)
  registered=$(root "f=$files/musegadget/sdk_token; if [ ! -e \$f ]; then echo none; exit; fi
    t=\$(cat \$f) || exit 1; if [ \"\$t\" = $token ]; then echo demo; else echo other; fi") || registered=
  case "${registered%$'\r'}" in
    none | demo) ;;
    other) echo "登録済みの SDK トークンがあるため中止しました" >&2; exit 1 ;;
    *) echo "SDK トークンを確認できないため中止しました" >&2; exit 1 ;;
  esac
  # 前回のダミーを選んで、トークンの変更や再ペアリングをしていることがある
  registered=$(root "for d in $files/accounts/demo[2-9]; do
      [ -e \$d ] || continue
      if [ -e \$d/pairing.json ]; then
        p=\$(cat \$d/pairing.json) || exit 1
        case \$p in *\\\"pairing_id\\\":\\\"\${d##*/}\\\"*) ;; *) echo other; exit ;; esac
      fi
      if [ -e \$d/sdk_token ]; then
        t=\$(cat \$d/sdk_token) || exit 1
        [ \"\$t\" = $token ] || { echo other; exit; }
      fi
    done; echo demo") || registered=
  case "${registered%$'\r'}" in
    demo) ;;
    other) echo "追加したダミーのアカウントに別の登録やトークンがあるため中止しました" >&2; exit 1 ;;
    *) echo "追加したダミーのアカウントを確認できないため中止しました" >&2; exit 1 ;;
  esac
  tmp=$(mktemp -d)
  # 接続先は存在しない .invalid なので、Muse には接続しない
  cat > "$tmp/pairing.json" <<'E'
{"access_token":"demo","refresh_token":"demo","node_id":"gadget-000000","username":"demo","api_url":"https://muse.invalid","api_url_v2":"https://muse.invalid","noise_host":"muse.invalid","access_token_saved_at":4102444800000,"pairing_id":"demo"}
E
  printf %s "$token" > "$tmp/sdk_token"
  export TZ=JST-9 # tzdata がない環境でも日本時間にする
  {
    echo 'C=content://com.android.calendar/calendars'
    echo 'A="caller_is_syncadapter=true&account_name=demo&account_type=LOCAL"'
    echo 'content delete --uri "$C?$A" --where "account_name='"'demo'"'"'
    echo 'content insert --uri "$C?$A" --bind account_name:s:demo --bind account_type:s:LOCAL --bind name:s:demo' \
      '--bind calendar_displayName:s:demo --bind calendar_color:i:-16738680 --bind calendar_access_level:i:700' \
      '--bind ownerAccount:s:demo --bind visible:i:1 --bind sync_events:i:1'
    echo 'id=$(content query --uri $C --projection _id --where "account_name='"'demo'"'" | sed "s/.*_id=//")'
    event '朝のミーティング' 'today 09:30' 'today 10:00'
    event '歯医者' 'today 15:00' 'today 16:00'
    event '家族で夕食' 'today 19:00' 'today 21:00'
    event '出張（日をまたぐ予定）' 'tomorrow 13:00' '3 days 11:00'
    event 'ゴミの日（毎週）' 'yesterday 08:00' '' --bind duration:s:P1800S --bind "rrule:s:'FREQ=WEEKLY'"
    TZ=UTC TZ_EVENT=UTC event '記念日（終日）' "$(date +%F)" "$(date -d tomorrow +%F)" --bind allDay:i:1
    event '取り消し済み（表示されない予定）' 'today 12:00' 'today 13:00' --bind eventStatus:i:2
  } > "$tmp/calendar.sh"
  device push -q "$tmp/pairing.json" "$tmp/sdk_token" "$tmp/calendar.sh" /data/local/tmp/ >/dev/null
  rm -rf "$tmp"
  device shell am force-stop $APP
  owner=$(root "stat -c %u:%g /data/data/$APP" | tr -d '\r')
  for ((i = 2; i <= count; i++)); do
    extra+="d=$files/accounts/demo$i; mkdir -p \$d; cp sdk_token \$d/; touch \$d/registered; echo Muse$i > \$d/muse-name
      sed s/\\\"pairing_id\\\":\\\"demo/\&$i/ pairing.json > \$d/pairing.json
      "
  done
  root "set -e; mkdir -p $files/musegadget; cd /data/local/tmp; cp pairing.json sdk_token $files/musegadget/
    rm -rf $files/accounts/demo[2-9] # 前回のダミーだけを消す。実際のアカウントのフォルダ名は UUID
    $extra
    chmod 600 $files/musegadget/*; chown -R $owner $files; rm pairing.json sdk_token"
  device shell 'sh /data/local/tmp/calendar.sh; rm /data/local/tmp/calendar.sh'
  # 遅いマシンでは -W が先に時間切れになるが、起動は続いている
  device shell am start -W -n $APP/.ui.MainActivity | grep -E 'Status: (ok|timeout)' >/dev/null ||
    { echo "アプリを起動できませんでした" >&2; exit 1; }
  echo "待機画面とサンプルの予定を用意しました"
}

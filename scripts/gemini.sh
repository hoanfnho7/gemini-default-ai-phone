#!/system/bin/sh
# AI Key Bridge — bản script độc lập đồng bộ với WatchScript.kt (Vivo OriginOS / iQOO).
# - "Hi Jovi" / Giữ nút nguồn / Giữ thanh cử chỉ -> đóng CopilotPanelWindow bằng Back (xác nhận rời focus).
# - Bỏ qua dòng "Focus leaving" để không tự kích hoạt lặp khi cửa sổ Tiểu V vừa đóng.
# - Giữ nguyên lớp phủ Gemini nếu FloatyActivity đang mở sẵn (không bắn lại keyevent 219 gây tắt lớp phủ).
# - Dập nhanh bàn phím (mInputShown=true) trong ~100ms trên Google App bản mới và tự chạm Micro (kèm calibrate_mic lọc đúng gói Google).

exec </dev/null >/dev/null 2>&1
trap "" HUP INT TERM
for cg in /sys/fs/cgroup /acct /dev/cg2_bpf; do echo $$ 2>/dev/null > "$cg/cgroup.procs"; done

GPKG='com.google.android.googlequicksearchbox'
GSVC="$GPKG/com.google.android.voiceinteraction.GsaVoiceInteractionService"
heal_assist() {
  role=$(timeout 2 cmd role get-role-holders android.app.role.ASSISTANT 2>/dev/null)
  if [ "${role#*"$GPKG"}" = "$role" ]; then
    timeout 2 cmd role add-role-holder android.app.role.ASSISTANT "$GPKG" >/dev/null 2>&1
  fi
  a=$(timeout 2 settings get secure assistant 2>/dev/null)
  v=$(timeout 2 settings get secure voice_interaction_service 2>/dev/null)
  s1=$(timeout 2 settings get secure assist_structure_enabled 2>/dev/null)
  s2=$(timeout 2 settings get secure assist_screenshot_enabled 2>/dev/null)
  if [ "$a" != "$GSVC" ] || [ "$v" != "$GSVC" ] || [ "$s1" = "0" ] || [ "$s2" = "0" ]; then
    timeout 2 settings put secure assistant "$GSVC" 2>/dev/null
    timeout 2 settings put secure voice_interaction_service "$GSVC" 2>/dev/null
    timeout 2 settings put secure assist_structure_enabled 1 2>/dev/null
    timeout 2 settings put secure assist_screenshot_enabled 1 2>/dev/null
    timeout 2 settings put secure visual_query_accessibility_detection_enabled 1 2>/dev/null
  fi
}

set -- $(wm size | tail -1 | sed 's/.*: //; s/x/ /')
SW=$1; SH=$2
MX=$((SW * 686 / 1000)); MY=$((SH * 940 / 1000))
D=$(wm density 2>/dev/null | tail -1 | sed 's/.*: //')
NAV=$(settings get secure navigation_mode 2>/dev/null)
if [ -n "$D" ] && [ "$D" -gt 0 ] 2>/dev/null; then
  MX=$((SW - 113 * D / 160))
  if [ "$NAV" = "0" ]; then
    MY=$((SH - 88 * D / 160))
  else
    MY=$((SH - 64 * D / 160))
  fi
fi
MIC_CACHE='/data/local/tmp/akb-mic-pos'
MIC_KEY="${SW}x${SH}_${D}_${NAV}"
if [ -f "$MIC_CACHE" ]; then
  read -r _ck _cx _cy < "$MIC_CACHE" 2>/dev/null
  if [ "$_ck" = "$MIC_KEY" ] && [ "$_cx" -gt 0 ] 2>/dev/null && [ "$_cy" -gt 0 ] 2>/dev/null; then
    MX=$_cx; MY=$_cy
  fi
fi

calibrate_mic() {
  timeout 3 uiautomator dump /data/local/tmp/akb-ui.xml >/dev/null 2>&1 || return 1
  _pkg_re='package="com\.google\.android\.(googlequicksearchbox|apps\.bard)"'
  _node=$(tr '<' '\n' < /data/local/tmp/akb-ui.xml 2>/dev/null | grep -E "$_pkg_re" | grep -E 'resource-id="[^"]*mic_button"' | head -n 1)
  [ -z "$_node" ] && _node=$(tr '<' '\n' < /data/local/tmp/akb-ui.xml 2>/dev/null | grep -E "$_pkg_re" | grep -iE 'content-desc="[^"]*(micr|voice|nói|giọng|speak)' | head -n 1)
  rm -f /data/local/tmp/akb-ui.xml 2>/dev/null
  [ -z "$_node" ] && return 1
  _b=$(echo "$_node" | sed -n 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/p')
  set -- $_b
  if [ "$#" -eq 4 ] && [ "$3" -gt "$1" ] 2>/dev/null && [ "$4" -gt "$2" ] 2>/dev/null; then
    _nx=$(( ($1 + $3) / 2 )); _ny=$(( ($2 + $4) / 2 ))
    if [ "$SH" -gt 0 ] 2>/dev/null && [ "$_ny" -le $((SH / 2)) ]; then return 1; fi
    MX=$_nx; MY=$_ny
    echo "$MIC_KEY $MX $MY" > "$MIC_CACHE" 2>/dev/null
    return 0
  fi
  return 1
}

while true; do
  logcat -b events -c
  line=$(logcat -b events -e 'Focus entering.*CopilotPanelWindow|ACTION_BUTTON_TO_START_FUNCTIONS' -m 1)
  [ -z "$line" ] && { sleep 1; continue; }
  case "$line" in
    *"Focus leaving"*) continue ;;
    *CopilotPanelWindow*)
      timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*CopilotPanelWindow' && input keyevent 4
      d=0
      while [ $d -lt 5 ]; do
        if ! timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*CopilotPanelWindow'; then break; fi
        input keyevent 4
        sleep 0.08
        d=$((d + 1))
      done
      sleep 0.5
      ;;
  esac
  _already_open=0
  timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity' && _already_open=1
  if [ "$_already_open" = "1" ]; then
    :
  elif dumpsys power 2>/dev/null | grep -q 'mWakefulness=Awake'; then
    input keyevent 219
  else
    input keyevent 224
    sleep 0.5
    input keyevent 219
  fi
  i=0
  while [ $i -lt 28 ]; do
    if timeout 2 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity'; then
      _kb=0; _kc=0
      while [ $_kc -lt 10 ]; do
        sleep 0.08
        if ! timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity'; then break; fi
        if timeout 1 dumpsys input_method 2>/dev/null | grep -q 'mInputShown=true'; then
          timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity' && input keyevent 4; _kb=1; break
        fi
        _kc=$((_kc + 1))
      done
      if [ "$_kb" = "1" ]; then sleep 0.25; else sleep 0.15; fi
      if [ "$_already_open" = "1" ] && timeout 1 dumpsys audio 2>/dev/null | grep -q 'pack:com.google.android.googlequicksearchbox'; then
        :
      else
        timeout 2 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity' && timeout 2 input tap $MX $MY
      fi
      sleep 0.35
      if timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity' && timeout 2 dumpsys input_method 2>/dev/null | grep -q 'mInputShown=true'; then
        timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity' && input keyevent 4; sleep 0.3
        calibrate_mic
        timeout 2 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity' && timeout 2 input tap $MX $MY
        sleep 0.25; timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity' && timeout 2 dumpsys input_method 2>/dev/null | grep -q 'mInputShown=true' && timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity' && input keyevent 4
      fi
      break
    fi
    if timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*VivoGlobalActionsDialogPlugin'; then break; fi
    [ $i -eq 6 ] && heal_assist
    [ $i -eq 7 ] && timeout 2 input keyevent 219
    [ $i -eq 13 ] && heal_assist
    [ $i -eq 14 ] && timeout 3 am force-stop com.google.android.googlequicksearchbox && sleep 1 && timeout 2 input keyevent 219
    sleep 0.2; i=$((i + 1))
  done
  sleep 0.5
done

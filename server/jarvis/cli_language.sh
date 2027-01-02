# Bootstrapping also runs before a Python interpreter is available.
jarvis_message() {
  case "${JARVIS_LANG:-${LANGUAGE:-${LC_ALL:-${LC_MESSAGES:-${LANG:-C}}}}}" in
    [Zz][Hh]|[Zz][Hh][-_.:]*|C|C.*|POSIX) printf '%s\n' "$1" ;;
    *) printf '%s\n' "$2" ;;
  esac
}

# sudo commonly preserves LANGUAGE, but drops application-specific variables.
# Only propagate our two fixed choices. Keep privileged commands and arguments identical.
case "${JARVIS_LANG:-}" in
  [Zz][Hh]|[Zz][Hh][-_.]*) export LANGUAGE=zh ;;
  [Ee][Nn]|[Ee][Nn][-_.]*) export LANGUAGE=en ;;
  *) unset JARVIS_LANG ;;
esac

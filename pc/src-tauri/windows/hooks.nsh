; Allow Transfer through Windows Firewall when it is installed, so phones can connect without the
; person having to answer a firewall prompt (and without Windows treating a new network as blocked).

!macro NSIS_HOOK_POSTINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Transfer" program="$INSTDIR\${MAINBINARYNAME}.exe"'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="Transfer" dir=in action=allow program="$INSTDIR\${MAINBINARYNAME}.exe" enable=yes profile=any'
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Transfer" program="$INSTDIR\${MAINBINARYNAME}.exe"'
!macroend

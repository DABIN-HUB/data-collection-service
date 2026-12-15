; electron-builder 提供版本、输出文件及同一份 x64 目录包，不使用默认覆盖、停进程和递归卸载路径。
!include MUI2.nsh
!include nsDialogs.nsh
!include LogicLib.nsh
!include x64.nsh
!define CANDIDATE_DIR "${PROJECT_DIR}\release\windows-candidate"
!define DELIVERY "${CANDIDATE_DIR}\delivery"
!include "${CANDIDATE_DIR}\identity.nsh"
!ifndef APP_64
  !error "缺少 Windows x64 目录包"
!endif
Name "${PRODUCT_NAME} ${VERSION} 未签名候选"
RequestExecutionLevel user
ShowInstDetails show
Var Action
Var Location
Var ClientOption
!ifdef WITH_BACKEND
Var LocalOption
Var Approval
Var RemoveBackendOption
!endif
Var VerifyOption
Var RemoveOption
Var AlternateOption

Page custom SelectMode ReadMode
!insertmacro MUI_PAGE_INSTFILES
!insertmacro addLangs

Function .onInit
  ; 未到达唯一成功出口时，解压、插件和用户取消均不能返回成功。
  SetErrorLevel 10
  ${If} ${Silent}
  ${OrIfNot} ${IsNativeAMD64}
    SetErrorLevel 10
    Abort
  ${EndIf}
  UserInfo::GetAccountType
  Pop $0
  ${If} $0 != "User"
    MessageBox MB_OK|MB_ICONSTOP "候选只允许以普通用户身份操作。"
    SetErrorLevel 10
    Abort
  ${EndIf}
  SetShellVarContext current
FunctionEnd

Function SelectMode
  !insertmacro MUI_HEADER_TEXT "选择候选操作" "只处理当前用户的指定版本，不启动程序、不注册服务、不恢复业务数据。"
  nsDialogs::Create 1018
  Pop $0
  ${If} $0 == error
    Quit
  ${EndIf}
  ${NSD_CreateRadioButton} 0 0 100% 12u "仅安装客户端，首次运行时在连接设置中核对外部服务（默认）"
  Pop $ClientOption
  ${NSD_Check} $ClientOption
!ifdef WITH_BACKEND
!ifdef SERVICE_REQUEST
  ${NSD_CreateRadioButton} 0 15u 100% 12u "客户端与本地后端首装或升级申请（服务须另审，旧服务须先受控停机）"
!else
  ${NSD_CreateRadioButton} 0 15u 100% 12u "客户端与本地后端离线安装申请（本包禁止激活服务）"
!endif
  Pop $LocalOption
!else
  ${NSD_CreateLabel} 0 15u 100% 12u "此候选不含后端程序，仅连接独立部署的服务。"
  Pop $0
!endif
  ${NSD_CreateRadioButton} 0 30u 100% 12u "恢复前只读核对：检查该位置的清单、归属和全部程序文件"
  Pop $VerifyOption
  ${NSD_CreateRadioButton} 0 45u 100% 12u "仅卸载本用户槽位（保留独立后端、配置、凭据、SQLite 和 Redis）"
  Pop $RemoveOption
!ifdef WITH_BACKEND
  ${NSD_CreateRadioButton} 0 60u 100% 12u "卸载本地申请槽并另存后端移除申请（不直接停服或删数据）"
  Pop $RemoveBackendOption
  ${NSD_CreateLabel} 0 75u 100% 12u "后端安装申请：填 Java 17 批准单 SHA-256，外接 Redis 仅 TCP 或 PING。"
  Pop $0
  ${NSD_CreateText} 0 88u 100% 12u ""
  Pop $Approval
  ${If} $LocalOption == 0
  ${OrIf} $RemoveBackendOption == 0
  ${OrIf} $Approval == 0
    Quit
  ${EndIf}
!endif
  ${NSD_CreateLabel} 0 104u 100% 24u "版本目录：$LOCALAPPDATA\Programs\WangbinCollector-Candidates\${SLOT}\A"
  Pop $0
  ${NSD_CreateCheckbox} 0 129u 100% 12u "改用同级 B 目录（恢复时全新安装，不覆盖 A）"
  Pop $AlternateOption
  ${If} $ClientOption == 0
  ${OrIf} $VerifyOption == 0
  ${OrIf} $RemoveOption == 0
  ${OrIf} $AlternateOption == 0
    Quit
  ${EndIf}
  nsDialogs::Show
FunctionEnd

Function ReadMode
  ; 不从缺失或冲突的控件状态推断用户授权。
  StrCpy $Action ""
  ${NSD_GetState} $ClientOption $0
  ${If} $0 == ${BST_CHECKED}
    StrCpy $Action "InstallClient"
  ${EndIf}
  ${NSD_GetState} $VerifyOption $0
  ${If} $0 == ${BST_CHECKED}
    ${If} $Action != ""
      Abort
    ${EndIf}
    StrCpy $Action "Verify"
  ${EndIf}
  ${NSD_GetState} $RemoveOption $0
  ${If} $0 == ${BST_CHECKED}
    ${If} $Action != ""
      Abort
    ${EndIf}
    StrCpy $Action "Remove"
  ${EndIf}
!ifdef WITH_BACKEND
  ${NSD_GetState} $RemoveBackendOption $0
  ${If} $0 == ${BST_CHECKED}
    ${If} $Action != ""
      Abort
    ${EndIf}
    StrCpy $Action "RemoveWithRequest"
  ${EndIf}
  ${NSD_GetState} $LocalOption $0
  ${If} $0 == ${BST_CHECKED}
    ${If} $Action != ""
      Abort
    ${EndIf}
    StrCpy $Action "InstallLocal"
    ${NSD_GetText} $Approval $1
    StrLen $2 $1
    ${If} $2 != 64
      MessageBox MB_OK|MB_ICONSTOP "须提供批准单的完整 SHA-256。"
      Abort
    ${EndIf}
    StrCpy $3 0
    ${DoWhile} $3 < 64
      StrCpy $4 $1 1 $3
      StrCpy $5 0
      ${Do}
        StrCpy $6 "0123456789abcdef" 1 $5
        ${If} $6 == ""
          MessageBox MB_OK|MB_ICONSTOP "批准单摘要须为十六进制。"
          Abort
        ${EndIf}
        IntOp $5 $5 + 1
      ${LoopUntil} $4 == $6
      IntOp $3 $3 + 1
    ${Loop}
    MessageBox MB_YESNO|MB_DEFBUTTON2|MB_ICONQUESTION "已核对独立批准单中的外部地址与探测方式？仅在明确批准 PING 时发送一次无凭据 PING，否则仅连接 TCP。" IDYES +2
      Abort
    InitPluginsDir
    ClearErrors
    FileOpen $2 "$PLUGINSDIR\approval.txt" w
    IfErrors 0 +2
      Abort
    FileWriteUTF16LE $2 "$1"
    FileClose $2
    IfErrors 0 +2
      Abort
  ${EndIf}
!endif
  ${If} $Action != "InstallClient"
!ifdef WITH_BACKEND
  ${AndIf} $Action != "InstallLocal"
  ${AndIf} $Action != "RemoveWithRequest"
!endif
  ${AndIf} $Action != "Verify"
  ${AndIf} $Action != "Remove"
    Abort
  ${EndIf}
  StrCpy $Location "A"
  ${NSD_GetState} $AlternateOption $0
  ${If} $0 == ${BST_CHECKED}
    StrCpy $Location "B"
  ${ElseIf} $0 != ${BST_UNCHECKED}
    Abort
  ${EndIf}
  StrCpy $INSTDIR "$LOCALAPPDATA\Programs\WangbinCollector-Candidates\${SLOT}\$Location"
  ${If} $Action == "Remove"
    MessageBox MB_YESNO|MB_DEFBUTTON2|MB_ICONEXCLAMATION "确认只卸载以下位置的已核验程序？ $INSTDIR" IDYES +2
      Abort
  ${ElseIf} $Action == "RemoveWithRequest"
    MessageBox MB_YESNO|MB_DEFBUTTON2|MB_ICONEXCLAMATION "确认卸载槽位并申请运维移除对应后端？保留配置和数据，服务须另行审批。 $INSTDIR" IDYES +2
      Abort
  ${EndIf}
FunctionEnd

Section "候选维护"
  SetErrorLevel 20
  InitPluginsDir
  ClearErrors
  SetOutPath "$PLUGINSDIR"
  IfErrors failed
  File "${PROJECT_DIR}\windows\Manage-Candidate.ps1"
  File "${DELIVERY}\payload.json"
  IfErrors failed
  ${If} $Action == "InstallClient"
!ifdef WITH_BACKEND
  ${OrIf} $Action == "InstallLocal"
!endif
    SetCompress off
    File /oname=client.7z "${APP_64}"
    SetCompress auto
    SetOutPath "$PLUGINSDIR\source\client"
    IfErrors failed
    Nsis7z::Extract "$PLUGINSDIR\client.7z"
    IfErrors failed
    ; 下游按固定清单逐文件核对，不能以解压返回值代替摘要。
    SetOutPath "$PLUGINSDIR\source"
    IfErrors failed
    File "${DELIVERY}\LICENSE"
    File "${DELIVERY}\THIRD-PARTY-NOTICES.md"
    IfErrors failed
!ifdef WITH_BACKEND
    ${If} $Action == "InstallLocal"
      SetOutPath "$PLUGINSDIR\source\server"
      IfErrors failed
      File "${DELIVERY}\collector.jar"
      IfErrors failed
    ${EndIf}
!endif
  ${EndIf}
  SetOutPath "$PLUGINSDIR"
  IfErrors failed
  DetailPrint "目标：$INSTDIR"
  ; 仅传枚举和编译期摘要，路径由 64 位受限入口重新确定。拒绝绕过执行策略。
  nsExec::ExecToStack '"$WINDIR\Sysnative\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -NonInteractive -File "$PLUGINSDIR\Manage-Candidate.ps1" -Action $Action -Location $Location -PayloadSha256 ${PAYLOAD_SHA256}'
  Pop $0
  Pop $1
  ${If} $0 != "0"
  ${OrIf} $1 != "OK|$Action|$Location|${PAYLOAD_SHA256}"
    SetErrorLevel 20
    MessageBox MB_OK|MB_ICONSTOP "未确认操作完成（$0）。请核对回执、策略、输入、占用或归属。保留现场，不强制重试。"
    Abort
  ${EndIf}
!ifdef WITH_BACKEND
  ${If} $Action == "InstallLocal"
    MessageBox MB_OK "已生成后端安装申请。请运维核对 server\backend-request.txt 后另行审批受控离线安装。未激活服务，连通不代表就绪。"
  ${ElseIf} $Action == "RemoveWithRequest"
    MessageBox MB_OK "仅已卸载用户槽。将同级 remove-$Location.txt 交运维独立审批。后端、服务及数据未变更。"
  ${EndIf}
!endif
  DetailPrint "选定的候选操作完成。未变更服务或业务数据。"
  SetErrorLevel 0
  Goto done
  failed:
    MessageBox MB_OK|MB_ICONSTOP "候选解压或临时目录异常。停止维护，核对空间、路径与权限。"
    Abort
  done:
SectionEnd

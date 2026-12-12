; DemuConnect Windows 安装程序（Inno Setup 6）
; 由 CI 在 windows-latest 上编译：ISCC.exe installer\demu-connect.iss
; 前置产物：build\compose\binaries\main-release\app\DemuConnect（jpackage app-image）

#define AppName "Demu 互联"
#define AppId "DemuConnect"
#define AppVersion "0.2.0"
#define AppPublisher "翰德姆"
#define AppExeName "DemuConnect.exe"

; 允许 CI 用 /DAppDirPath=... 覆盖，避免路径变动后脚本失效
#ifndef AppDirPath
  #define AppDirPath "..\build\compose\binaries\main-release\app\DemuConnect"
#endif

[Setup]
AppId={{6F1B2C74-9C4E-4B2A-9E7D-3A5C1D8B0E42}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher={#AppPublisher}
AppPublisherURL=https://demu.handemu.com
AppSupportURL=https://github.com/wjx2951874/DemuConnect
AppUpdatesURL=https://github.com/wjx2951874/DemuConnect/releases
; 目录固定英文，避免中文路径给后面的命令行和日志添麻烦；显示名才用中文
DefaultDirName={autopf}\{#AppId}
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
; 显示品牌欢迎页，而不是一上来就问装哪里
DisableWelcomePage=no
OutputDir=..\build\installer
OutputBaseFilename=DemuConnect-Setup-{#AppVersion}
SetupIconFile=app-icon.ico
; 左侧大图 + 右上角小图：Inno 默认那套蓝色纸箱模板只有这两个位置能换，
; 换成品牌渐变 + 应用图标，至少不会一看就是「野生安装包」
WizardImageFile=wizard-image.bmp
WizardSmallImageFile=wizard-small.bmp
; modern 跟随系统深浅色，120% 尺寸让字和留白舒展些
WizardStyle=modern dynamic
WizardSizePercent=120
Compression=lzma2/max
SolidCompression=yes
; 装到当前用户目录，不需要管理员权限，避免 UAC 弹窗（也便于开机自启写 HKCU）
PrivilegesRequired=lowest
AllowNoIcons=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
UninstallDisplayIcon={app}\{#AppExeName}
UninstallDisplayName={#AppName}

#if FileExists(AddBackslash(SourcePath) + "ChineseSimplified.isl")
[Languages]
Name: "cn"; MessagesFile: "ChineseSimplified.isl"
#endif

; 语言包只覆盖通用词条，品牌口吻和首页说明在这里自己写
[Messages]
; 占位符用 [name]，不是 %1
WelcomeLabel1=欢迎安装 [name]
WelcomeLabel2=装好之后，这台电脑就能被手机连上：投屏遥控、传文件、同步通知，全都走一条通道。%n%n点「下一步」开始。
FinishedHeadingLabel=装好了
FinishedLabel=[name] 已经装在这台电脑上。托盘里会常驻一个图标，关掉窗口也会继续在后台听手机。

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务："; Flags: checkedonce
Name: "autostart"; Description: "开机自动启动（在托盘常驻）"; GroupDescription: "附加任务："

[Files]
Source: "{#AppDirPath}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExeName}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExeName}"; Tasks: desktopicon

[Registry]
; 勾了「开机自启」才写注册表；--tray 让它开机时直接缩到托盘，不弹主窗口
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "DemuConnect"; ValueData: """{app}\{#AppExeName}"" --tray"; Flags: uninsdeletevalue; Tasks: autostart

[Run]
Filename: "{app}\{#AppExeName}"; Description: "立即运行 {#AppName}"; Flags: nowait postinstall skipifsilent

; 卸载故意不清 %APPDATA%\DemuConnect：那里是配对记录、消息库和账号凭据，
; 重装后还能接着用；真要清就手动删。

; Inno Setup 6 script for Personal Server.   Build:  scripts\make-installer.ps1   (needs Inno Setup 6 from jrsoftware.org)
; NOT COMPILED OR RUN during development: this project was written on Linux. Compile it once on Windows and run the checks in docs\DEVICE_CHECKLIST.md.

#ifndef AppVersion
  #define AppVersion "1.3.0"
#endif
#define AppName "Personal Server"
#define AppExe "PersonalServer.exe"
#define Published "..\dist\PersonalServer"

[Setup]
AppId={{A6763116-0E6F-40B3-95AD-7FF86983B470}
AppName={#AppName}
AppVersion={#AppVersion}
AppPublisher=Personal Server
DefaultDirName={autopf}\{#AppName}
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
; Installs for the current user only: no administrator rights are needed (the firewall rule asks separately, once).
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=commandline
OutputDir=..\dist\installer
OutputBaseFilename=PersonalServer-Setup
SetupIconFile=..\src\PersonalServer.App\Assets\app.ico
UninstallDisplayIcon={app}\{#AppExe}
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0.17763
CloseApplications=no

[Tasks]
Name: "autostart"; Description: "Start Personal Server when I sign in to Windows"; GroupDescription: "Options:"
Name: "firewall"; Description: "Let my other devices reach this PC on my home or work network (Windows asks for permission once)"; GroupDescription: "Options:"
Name: "winfsp"; Description: "Install WinFsp so my devices appear as drives in File Explorer"; GroupDescription: "Options:"; Check: not WinFspInstalled

[Files]
Source: "{#Published}\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion createallsubdirs
#ifexist "redist\winfsp.msi"
Source: "redist\winfsp.msi"; DestDir: "{tmp}"; Flags: deleteafterinstall; Tasks: winfsp
#endif

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExe}"

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "PersonalServer"; ValueData: """{app}\{#AppExe}"" --minimized"; Flags: uninsdeletevalue; Tasks: autostart

[Run]
; Ask Windows to run Personal Server on the power-saving graphics chip (only this program's own entry; a choice already made is kept).
Filename: "{app}\{#AppExe}"; Parameters: "--set-graphics-preference"; Flags: runhidden waituntilterminated; StatusMsg: "Keeping Personal Server off the discrete graphics card..."
Filename: "{app}\{#AppExe}"; Parameters: "--allow-firewall"; Flags: runhidden waituntilterminated; Tasks: firewall; StatusMsg: "Adding the firewall rule..."
#ifexist "redist\winfsp.msi"
Filename: "msiexec.exe"; Parameters: "/i ""{tmp}\winfsp.msi"" /qb"; Verb: "runas"; Flags: shellexec waituntilterminated; Tasks: winfsp; StatusMsg: "Installing WinFsp..."
#else
Filename: "https://winfsp.dev/rel/"; Flags: shellexec nowait; Tasks: winfsp; StatusMsg: "Opening the WinFsp download page..."
#endif
Filename: "{app}\{#AppExe}"; Description: "Start Personal Server"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{app}\{#AppExe}"; Parameters: "--quit"; Flags: runhidden waituntilterminated; RunOnceId: "QuitApp"
Filename: "{app}\{#AppExe}"; Parameters: "--remove-firewall"; Flags: runhidden waituntilterminated; RunOnceId: "RemoveFirewall"
Filename: "{app}\{#AppExe}"; Parameters: "--remove-graphics-preference"; Flags: runhidden waituntilterminated; RunOnceId: "RemoveGraphicsPreference"

[Code]
function WinFspInstalled: Boolean;
var
  dir: String;
begin
  Result := RegQueryStringValue(HKLM, 'SOFTWARE\WinFsp', 'InstallDir', dir) or
            RegQueryStringValue(HKLM32, 'SOFTWARE\WinFsp', 'InstallDir', dir);
  if Result then Result := dir <> '';
end;

// Ask a running copy to finish what it is doing and exit, so its files can be replaced.
procedure AskRunningCopyToQuit;
var
  exe: String;
  code: Integer;
begin
  exe := ExpandConstant('{app}\{#AppExe}');
  if FileExists(exe) then
  begin
    Exec(exe, '--quit', '', SW_HIDE, ewWaitUntilTerminated, code);
    Sleep(2500);
  end;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  AskRunningCopyToQuit;
  Result := '';
end;

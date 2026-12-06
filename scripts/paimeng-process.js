var pid = String(WScript.Arguments.Item(0));
if (!/^\d+$/.test(pid)) WScript.Quit(2);

var wmi = GetObject("winmgmts:\\\\.\\root\\cimv2");
var processes = new Enumerator(wmi.ExecQuery(
  "SELECT CreationDate FROM Win32_Process WHERE ProcessId = " + pid
));
if (!processes.atEnd()) WScript.Echo(processes.item().CreationDate);

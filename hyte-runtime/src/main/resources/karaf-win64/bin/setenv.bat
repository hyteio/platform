@echo off

rem Get Current DateTime stamp (wmic is no longer installed on current Windows releases)
for /f %%x in ('powershell -NoProfile -NonInteractive -Command "Get-Date -Format yyyyMMddHHmmss"') do SET KARAF_STARTDATE=%%x

rem
rem handle specific scripts; the SCRIPT_NAME is exactly the name of the Karaf
rem script; for example karaf.bat, start.bat, stop.bat, admin.bat, client.bat, ...
rem The Karaf scripts set KARAF_SCRIPT with its quotes ("client.bat"): strip them first.
rem
rem if "%HYTE_KARAF_SCRIPT%" == "SCRIPT_NAME" (
rem   Actions go here...
rem )

SET HYTE_KARAF_SCRIPT=%KARAF_SCRIPT:"=%
SET HYTE_TOOL_SCRIPT=
IF /I "%HYTE_KARAF_SCRIPT%" == "client.bat" SET HYTE_TOOL_SCRIPT=true
IF /I "%HYTE_KARAF_SCRIPT%" == "status.bat" SET HYTE_TOOL_SCRIPT=true
IF /I "%HYTE_KARAF_SCRIPT%" == "stop.bat" SET HYTE_TOOL_SCRIPT=true

rem Options set in EXTRA_JAVA_OPTS before startup are kept and added last, so they win over the defaults below.
rem start.bat calls this file and then runs karaf.bat, which calls it again: save them only the first time.
if not defined HYTE_SETENV_LOADED set HYTE_USER_JAVA_OPTS=%EXTRA_JAVA_OPTS%
set HYTE_SETENV_LOADED=true

rem They are for the server only: in the tools, a debug port or an agent would clash with the running server.
set HYTE_SERVER_JAVA_OPTS=%HYTE_USER_JAVA_OPTS%
IF "%HYTE_TOOL_SCRIPT%" == "true" SET HYTE_SERVER_JAVA_OPTS=
IF /I "%HYTE_KARAF_SCRIPT%" == "shell.bat" SET HYTE_SERVER_JAVA_OPTS=
IF /I "%HYTE_KARAF_SCRIPT%" == "instance.bat" SET HYTE_SERVER_JAVA_OPTS=

IF "%HYTE_TOOL_SCRIPT%" == "true" (
    set JAVA_MIN_MEM=16M
    set JAVA_MAX_MEM=128M
) ELSE (
    set JAVA_MIN_MEM=512M
    set JAVA_MAX_MEM=2G
    set JAVA_GC_LOG_OPTS=-Xlog:gc*:file=data\log\gc.log:time,hostname,uptime,pid,tags,level:filecount=16,filesize=16M
    set JAVA_SP_LOG_OPTS=-Xlog:safepoint*:file=data\log\safepoints.log:time,hostname,uptime,pid,tags,level:filecount=16,filesize=16m
)

rem
rem general settings which should be applied for all scripts go here; please keep
rem in mind that it is possible that scripts might be executed more than once, e.g.
rem in example of the start script where the start script is executed first and the
rem karaf script afterwards.
rem

rem Begin HYTE
set JAVA_G1_GC_OPTS=-XX:+UseG1GC -XX:+UseStringDeduplication -XX:MaxGCPauseMillis=800 
set JAVA_HEAPDUMP_OPTS=-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=data\log\jvm-heapdump-%KARAF_STARTDATE%.hprof
set JAVA_NET_OPTS=-Dnetworkaddress.cache.ttl=60 -Dsun.net.client.defaultConnectTimeout=30000 -Dsun.net.client.defaultReadTimeout=300000
rem END HYTE

set LOG4SHELL_OPTS=-Dlog4j2.formatMsgNoLookups=true -Djdk.util.zip.disableZip64ExtraFieldValidation=true
rem Karaf's scripts do not read JAVA_MIN_MEM or JAVA_MAX_MEM: pass the heap flags in EXTRA_JAVA_OPTS
set EXTRA_JAVA_OPTS=-Xms%JAVA_MIN_MEM% -Xmx%JAVA_MAX_MEM% %JAVA_G1_GC_OPTS% %JAVA_GC_LOG_OPTS% %JAVA_SP_LOG_OPTS% %JAVA_HEAPDUMP_OPTS% %JAVA_NET_OPTS% %LOG4SHELL_OPTS% %HYTE_SERVER_JAVA_OPTS%
rem SET KARAF_HOME
rem SET KARAF_DATA
rem SET KARAF_BASE
rem SET KARAF_ETC
rem SET KARAF_OPTS

rem
rem The following section shows the possible configuration options for the default 
rem karaf scripts
rem
rem Window name of the windows console
rem SET KARAF_TITLE
rem Location of Java installation
rem SET JAVA_HOME
rem Minimum memory for the JVM
rem SET JAVA_MIN_MEM
rem Maximum memory for the JVM
rem SET JAVA_MAX_MEM
rem Minimum perm memory for the JVM
rem SET JAVA_PERM_MEM
rem Maximum perm memory for the JVM
rem SET JAVA_MAX_PERM_MEM
rem Additional JVM options
rem SET EXTRA_JAVA_OPTS 
rem Karaf home folder
rem SET KARAF_HOME
rem Karaf data folder
rem SET KARAF_DATA
rem Karaf base folder
rem SET KARAF_BASE
rem Karaf etc folder
rem SET KARAF_ETC
rem First citizen Karaf options
rem SET KARAF_SYSTEM_OPTS
rem Additional available Karaf options
rem SET KARAF_OPTS
rem Enable debug mode
rem SET KARAF_DEBUG


@echo off
setlocal EnableExtensions DisableDelayedExpansion

rem Windows launcher delegating pure Git view/session commands to parent Gradle tasks.
rem Forwards the raw command tail untouched so commas, semicolons, '=', quotes, and '&' are preserved.
for %%I in ("%~dp0..") do set "PARENT_DIR=%%~fI"
set "CALLER_PWD=%CD%"

if "%~1"=="" goto :usage

set "SUBCMD=%~1"
set "FIRST_TOKEN=%1"
set RAW_ALL=%*

if /I "%SUBCMD%"=="clone" (set "GRADLE_TASK=viewClone" & goto :run)
if /I "%SUBCMD%"=="verify" (set "GRADLE_TASK=viewVerify" & goto :run)
if /I "%SUBCMD%"=="sync" (set "GRADLE_TASK=viewSync" & goto :run)
if /I "%SUBCMD%"=="merge" (set "GRADLE_TASK=viewMerge" & goto :run)
if /I "%SUBCMD%"=="status" (set "GRADLE_TASK=viewStatus" & goto :run)
if /I "%SUBCMD%"=="list" (set "GRADLE_TASK=viewList" & goto :run)
if /I "%SUBCMD%"=="destroy" (set "GRADLE_TASK=viewDestroy" & goto :run)
if /I "%SUBCMD%"=="help" goto :usage_ok
if /I "%SUBCMD%"=="-h" goto :usage_ok
if /I "%SUBCMD%"=="--help" goto :usage_ok

echo Unknown view-clone command: %SUBCMD% 1>&2
goto :usage

:run
setlocal EnableDelayedExpansion
set "TAIL=!RAW_ALL:*%FIRST_TOKEN%=!"
call "%PARENT_DIR%\gradlew.bat" -p "%PARENT_DIR%" --console=plain "-PviewCallerDir=%CALLER_PWD%" %GRADLE_TASK%!TAIL!
exit /b %ERRORLEVEL%

:usage_ok
call :print_usage
exit /b 0

:usage
call :print_usage 1>&2
exit /b 1

:print_usage
echo Usage: view-clone ^<command^> [options]
echo Commands: clone, verify, sync, merge, status, list, destroy
echo Common options: --target, --views-root ^(env: GIT_VIEW_ROOT^), --session, --batch, --batches, --count, --repos, --slug, --base, --setup-cmd, --verify-cmd, --pre-merge-cmd, --offline
echo Merge flags: --verify, --keep, --merge-dry-run, --push
echo Sync flags: --merge, --fetch
echo Status flags: --json
echo Destroy flags: --force, --keep-branches
exit /b 0

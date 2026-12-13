@echo off
set JAVA_HOME=C:\Program Files\Android\Android Studio\jbr
if not exist C:\gradle-ascii mkdir C:\gradle-ascii
set GRADLE_USER_HOME=C:\gradle-ascii
if not exist C:\gtmp mkdir C:\gtmp
set TEMP=C:\gtmp
set TMP=C:\gtmp
cd /d C:\CallRadar
echo UT_START > _ut.log
call gradlew.bat --no-daemon --no-configuration-cache :app:testOnestoreDebugUnitTest --tests "com.callradar.app.parse.*" >> _ut.log 2>&1
if errorlevel 1 (echo UT_FAILED >> _ut.log & exit /b 1)
echo UT_DONE >> _ut.log

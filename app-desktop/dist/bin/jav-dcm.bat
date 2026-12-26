@echo off
rem Jav device control (CLI). Needs Java 21 or newer (JAVA_HOME, else java on the PATH).
set "HERE=%~dp0.."
set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java"
"%JAVA%" -Djav.release=true -Djava.awt.headless=true -cp "%HERE%\lib\*" jav.dcm.desktop.MainKt %*

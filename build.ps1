# Build, test and run Seatwise with only a JDK (21 or newer).
#   .\build.ps1        compile + run the tests
#   .\build.ps1 run    compile + start the server on http://127.0.0.1:8090
param([string]$Mode = "test")
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
if (Test-Path out) { Remove-Item -Recurse -Force out }
$sources = Get-ChildItem -Recurse -Filter *.java src | ForEach-Object { $_.FullName }
javac --release 21 -d out $sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Copy-Item -Recurse src\main\resources\static out\static
if ($Mode -eq "run") { java -cp out dev.haytame.seatwise.Main; exit $LASTEXITCODE }
java -cp out dev.haytame.seatwise.SeatwiseTests
exit $LASTEXITCODE

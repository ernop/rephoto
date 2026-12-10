# Runs the unit tests and builds Rephoto signed with the key in signing/ on Windows.
# Output: out/rephoto-<versionName>.apk, the only APK kept there.
$ErrorActionPreference = 'Stop'

$saved = $env:JAVA_HOME, $env:ANDROID_HOME, $env:PATH
Push-Location $PSScriptRoot
try {
    if (-not $env:JAVA_HOME) {
        $jdk = Get-ChildItem -Directory "$env:USERPROFILE\.local\opt\jdk-21*" -ErrorAction SilentlyContinue | Sort-Object Name | Select-Object -Last 1
        if ($jdk -and (Test-Path (Join-Path $jdk.FullName 'bin\java.exe'))) {
            $env:JAVA_HOME = $jdk.FullName
        } else {
            throw "JAVA_HOME is not set and no JDK 21 installation was found under $env:USERPROFILE\.local\opt."
        }
    }
    $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
    if (-not $env:ANDROID_HOME) {
        $sdk = "$env:LOCALAPPDATA\Android\Sdk"
        if (Test-Path $sdk) {
            $env:ANDROID_HOME = $sdk
        } else {
            throw "ANDROID_HOME is not set and $sdk does not exist."
        }
    }

    if (-not (Test-Path signing\rephoto.p12) -or -not (Test-Path signing\password.txt)) {
        throw "No signing key in $PSScriptRoot\signing\: run new-signing-key.sh on the primary build host or copy your existing rephoto.p12 and password.txt here. Never mint a second key for an already-installed phone."
    }

    if (Test-Path out) { Remove-Item out\rephoto-*.apk }
    & .\gradlew.bat --no-daemon --quiet :app:testDebugUnitTest :app:assembleRelease
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }

    $version = (Select-String -Path app\build.gradle.kts -Pattern '^ *versionName = "(.*)"$').Matches[0].Groups[1].Value
    $apk = "out\rephoto-$version.apk"
    New-Item -ItemType Directory -Force out | Out-Null
    Copy-Item app\build\outputs\apk\release\app-release.apk $apk

    $expectedCertFile = 'signing\expected-cert.sha256'
    if (Test-Path $expectedCertFile) {
        $expectedSha = (Get-Content $expectedCertFile -Raw).Trim()
        $apksigner = Get-ChildItem -Path "$env:ANDROID_HOME\build-tools\*\apksigner.bat" -ErrorAction SilentlyContinue | Sort-Object FullName | Select-Object -Last 1
        if (-not $apksigner) { throw "Missing apksigner.bat under $env:ANDROID_HOME\build-tools\ to verify $expectedCertFile" }
        $certs = & $apksigner.FullName verify --print-certs $apk
        if ($LASTEXITCODE -ne 0) { throw "apksigner could not verify $apk" }
        $certMatch = $certs | Select-String 'certificate SHA-256 digest: ([0-9a-fA-F]+)' | Select-Object -First 1
        $digest = if ($certMatch) { $certMatch.Matches[0].Groups[1].Value } else { '' }
        if ($digest -ne $expectedSha) {
            Remove-Item $apk
            throw "The build was signed by certificate $digest, not expected $expectedSha, so the phone would refuse it as an update."
        }
    }
    "Built $apk"
}
finally {
    Pop-Location
    $env:JAVA_HOME, $env:ANDROID_HOME, $env:PATH = $saved
}

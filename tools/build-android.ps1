param([string] $SigningKey)

$ErrorActionPreference = 'Stop'
$project = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$deps = Join-Path $project '.deps'
$jdk = (Get-ChildItem -LiteralPath $deps -Directory -Filter 'jdk-*' | Select-Object -First 1).FullName
$java = Join-Path $jdk 'bin/java.exe'
$jar = Join-Path $jdk 'bin/jar.exe'
$keytool = Join-Path $jdk 'bin/keytool.exe'
$aapt = Join-Path $deps 'aapt2.exe'
$android = Join-Path $deps 'android-aosp.jar'
$androidClasses = Join-Path $deps 'android-classes.jar'
$bindings = Join-Path $deps 'classes.jar'
$manifest = Join-Path $project 'android/app/src/main/AndroidManifest.xml'
$out = Join-Path $deps ('apk-' + [Guid]::NewGuid().ToString('n'))
$classes = Join-Path $out 'classes'
$payload = Join-Path $out 'payload'
$generated = Join-Path $out 'generated'
$manifestForBuild = Join-Path $out 'AndroidManifest.xml'
$classesZip = Join-Path $out 'classes.jar'
$unsigned = Join-Path $out 'unsigned.apk'
$signed = Join-Path $project 'android/SafeHavenVPN-debug.apk'
if ([string]::IsNullOrWhiteSpace($SigningKey)) {
    $keyFolder = Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'SafeHaven VPN'
    New-Item -ItemType Directory -Path $keyFolder -Force | Out-Null
    $SigningKey = Join-Path $keyFolder 'android-test.p12'
}
$key = $SigningKey
function Assert-Command([string] $name) {
    if ($LASTEXITCODE -ne 0) { throw ("Failed: " + $name) }
}
New-Item -ItemType Directory -Force -Path $classes,$payload,$generated | Out-Null
$xml = Get-Content -LiteralPath $manifest -Raw -Encoding utf8
$xml = $xml.Replace('<manifest ', '<manifest package="ru.myvpn.client" ').Replace('<application ', '<application android:extractNativeLibs="true" android:debuggable="true" ')
[IO.File]::WriteAllText($manifestForBuild, $xml, [Text.UTF8Encoding]::new($false))
Push-Location -LiteralPath $project
try {
    # AAPT2's Windows directory scan needs a path relative to the project when its name contains Cyrillic.
    $relativeOut = Join-Path '.deps' (Split-Path -Leaf $out)
    $compiledResources = Join-Path $relativeOut 'resources.zip'
    & $aapt compile --dir 'android/app/src/main/res' -o $compiledResources
    Assert-Command 'Android resource compilation'
    & $aapt link -I $android --manifest (Join-Path $relativeOut 'AndroidManifest.xml') --min-sdk-version 34 --target-sdk-version 36 --version-code 15 --version-name 0.15 --java (Join-Path $relativeOut 'generated') -o (Join-Path $relativeOut 'unsigned.apk') $compiledResources
    Assert-Command 'Android manifest and resource link'
} finally {
    Pop-Location
}
$sources = Get-ChildItem -LiteralPath (Join-Path $project 'android/app/src/main/java'),$generated -Recurse -Filter '*.java' | Select-Object -ExpandProperty FullName
& $java -jar (Join-Path $deps 'ecj.jar') -17 -proc:none -nowarn -encoding UTF-8 -cp "$androidClasses;$bindings" -d $classes $sources
Assert-Command 'Java compilation'
& $jar cf $classesZip -C $classes .
Assert-Command 'Java bytecode archive'
& $java -cp (Join-Path $deps 'r8.jar') com.android.tools.r8.D8 --min-api 34 --lib $androidClasses --lib $jdk --output $payload $classesZip $bindings
Assert-Command 'D8'
$native = Join-Path $out 'libbox'
New-Item -ItemType Directory -Path $native | Out-Null
tar.exe -xf (Join-Path $deps 'libbox.aar') -C $native 'jni/arm64-v8a' 'jni/x86_64'
Assert-Command 'native library extraction'
Move-Item -LiteralPath (Join-Path $native 'jni') -Destination (Join-Path $payload 'lib')
& $jar uf $unsigned -C $payload .
Assert-Command 'APK package'
if (-not (Test-Path -LiteralPath $key)) {
    & $keytool -genkeypair -keystore $key -storetype PKCS12 -storepass android -alias androiddebugkey -keypass android -dname 'CN=MyVpn local debug' -keyalg RSA -keysize 2048 -validity 365
    Assert-Command 'debug key'
}
& $java -cp (Join-Path $deps 'apksig.jar') (Join-Path $PSScriptRoot 'Sign.java') $unsigned $signed $key
Assert-Command 'APK signing and signature verification'
& $aapt dump badging $signed | Select-String -Pattern '^package:|^application:|^application-label:|^sdkVersion:|^targetSdkVersion:|^launchable-activity:|^native-code:'
Assert-Command 'APK metadata'
Get-Item -LiteralPath $signed


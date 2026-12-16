param([string]$Sdk=$env:ANDROID_HOME,[string]$OutDir="",$KeyDir="")
$ErrorActionPreference='Stop'
Set-Location -LiteralPath $PSScriptRoot
if(!$Sdk){ throw 'Set ANDROID_HOME to the SDK root' }
if(!$OutDir){$OutDir=Join-Path $PSScriptRoot "release"}
if(!$KeyDir){$KeyDir=Join-Path $PSScriptRoot "private"}
$tools=Join-Path $Sdk 'build-tools\35.0.0'
$android=Join-Path $Sdk 'platforms\android-34\android.jar'
$build=Join-Path $PSScriptRoot ("build\"+[guid]::NewGuid().ToString('N').Substring(0,8))
$gen=Join-Path $build 'gen'
$cls=Join-Path $build 'classes'
$test=Join-Path $build 'tests'
$bin=Join-Path $build 'dex'
$java=Join-Path $env:JAVA_HOME 'bin'
function Invoke-CheckedTool {
 $exe=$args[0]
 $options=$args[1..($args.Count-1)]
 & $exe @options
 if ($LASTEXITCODE -ne 0){throw "Failed: $exe, exit $LASTEXITCODE"}
}
New-Item -ItemType Directory -Path $gen,$cls,$test,$bin,$OutDir,$KeyDir -Force | Out-Null
$javac=Join-Path $java 'javac.exe'
$jvm=Join-Path $java 'java.exe'
$aapt=Join-Path $tools 'aapt2.exe'
$signer=Join-Path $tools 'lib\apksigner.jar'
$zxing=Join-Path $PSScriptRoot 'lib\zxing-core-3.5.4.jar'
if((Get-FileHash -Algorithm SHA256 -LiteralPath $zxing).Hash -ne '71DE5D89341B5FCF5DD89DA7F44E84D825D0E084CDF3EC77C9ABE26B0F0CEB13'){throw 'ZXing checksum mismatch'}
Invoke-CheckedTool $aapt compile --dir res -o "$build\r.zip"
Invoke-CheckedTool $aapt link -o "$build\base.apk" -I $android --manifest AndroidManifest.xml --java $gen --min-sdk-version 26 --target-sdk-version 34 --version-code 9 --version-name "0.4.2" "$build\r.zip"
$files=(Get-ChildItem -Path src,$gen -Filter '*.java' -Recurse).FullName
& $javac '-J-Duser.language=en' -encoding UTF-8 -source 8 -target 8 -bootclasspath "$tools\core-lambda-stubs.jar;$android" -cp $zxing -d $cls @files
if ($LASTEXITCODE -ne 0) {throw 'compile failed'}
Invoke-CheckedTool $javac -encoding UTF-8 -cp $cls -d $test tests\Check.java
Invoke-CheckedTool $jvm -cp "$cls;$test" home.moonbell.Check
Invoke-CheckedTool "$java\jar.exe" cf "$build\app.jar" -C $cls .
Invoke-CheckedTool $jvm -cp "$tools\lib\d8.jar" com.android.tools.r8.D8 --release --lib $android --min-api 26 --output $bin "$build\app.jar" $zxing
Invoke-CheckedTool "$java\jar.exe" uf "$build\base.apk" -C $bin classes.dex
Invoke-CheckedTool "$tools\zipalign.exe" -f -p 4 "$build\base.apk" "$build\aligned.apk"
$keystore=Join-Path $KeyDir "moonbell.p12"
$secret=Join-Path $KeyDir "key.pass"
if(!(Test-Path -LiteralPath $keystore)){
  $buf=New-Object byte[] 32
  [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($buf)
  [IO.File]::WriteAllText($secret,[Convert]::ToBase64String($buf))
  Invoke-CheckedTool "$java\keytool.exe" -genkeypair -keystore $keystore -storetype PKCS12 '-storepass:file' $secret -alias moonbell -keyalg RSA -keysize 3072 -validity 7300 -dname "CN=MoonBell Local"
}
$apk=Join-Path $OutDir 'MoonBell-0.4.2.apk'
Invoke-CheckedTool $jvm -jar $signer sign --out $apk --ks $keystore --ks-pass "file:$secret" --v4-signing-enabled false "$build\aligned.apk"
Invoke-CheckedTool $jvm -jar $signer verify --verbose --print-certs $apk
Invoke-CheckedTool "$tools\zipalign.exe" -c 4 $apk
Get-FileHash -Algorithm SHA256 -LiteralPath $apk | Format-List

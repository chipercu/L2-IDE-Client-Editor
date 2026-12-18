param([string]$Jdk = $env:JAVA_HOME)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
if (!$Jdk) { $Jdk = Split-Path (Split-Path (Get-Command javac.exe).Source) }
$java = Join-Path $Jdk 'bin/java.exe'
$javac = Join-Path $Jdk 'bin/javac.exe'
$jar = Join-Path $Jdk 'bin/jar.exe'
$rev = 'a22fbfde4758f0e001c9ccfe62c61ab971f76e64'
$platform = '231.9392.1'
$central = 'https://repo.maven.apache.org/maven2'
$urls = @{
    'aircompressor.jar' = "$central/io/airlift/aircompressor/0.27/aircompressor-0.27.jar"
    'annotations.jar' = "$central/org/jetbrains/annotations/24.0.1/annotations-24.0.1.jar"
    'kotlin.jar' = "$central/org/jetbrains/kotlin/kotlin-stdlib/1.8.0/kotlin-stdlib-1.8.0.jar"
    'gson.jar' = "$central/com/google/code/gson/gson/2.10.1/gson-2.10.1.jar"
    'joml.jar' = "$central/org/joml/joml/1.10.5/joml-1.10.5.jar"
    'L2io.zip' = "https://codeload.github.com/acmi/L2io/zip/$rev"
}
New-Item .local/sdk -ItemType Directory -Force | Out-Null
foreach ($line in Get-Content dependencies.sha256) {
    $hash, $file = $line.Split(' ')
    $module = [IO.Path]::GetFileNameWithoutExtension($file)
    $url = $urls[$file]
    if (!$url) {
        $url = "https://www.jetbrains.com/intellij-repository/releases/com/jetbrains/intellij/platform/$module/$platform/$module-$platform.jar"
    }
    $path = if ($file -eq 'L2io.zip') { '.local/L2io.zip' } else { ".local/sdk/$file" }
    if (!(Test-Path $path)) {
        curl.exe -fsSL --retry 2 $url -o $path
        if ($LASTEXITCODE) { throw "Download failed: $file" }
    }
    if ((Get-FileHash $path).Hash -ne $hash) { throw "Wrong SHA256: $path" }
}

$work = "build/run-$([Guid]::NewGuid().ToString('N'))"
$lib = "$work/L2Exporter/lib"
New-Item $lib,"$work/classes/META-INF" -ItemType Directory -Force | Out-Null
tar.exe -xf .local/L2io.zip -C $work
if ($LASTEXITCODE) { throw 'Invalid L2io archive' }
$io = "$work/L2io-$rev"
Copy-Item "$io/LICENSE" "$work/classes/META-INF/LICENSE-L2io.txt"
Copy-Item .local/sdk/gson.jar,.local/sdk/joml.jar,.local/sdk/aircompressor.jar $lib
$src = (Get-ChildItem src/main/java,"$io/src/main/java" -Recurse -Filter *.java).FullName
& $javac --release 17 -encoding UTF-8 -classpath '.local/sdk/*' -d "$work/classes" $src
if ($LASTEXITCODE) { throw 'Compilation failed' }
& $jar cf "$lib/exporter.jar" -C "$work/classes" . -C src/main/resources .
if ($LASTEXITCODE) { throw 'JAR packaging failed' }
$tests = (Get-ChildItem src/test/java -Recurse -Filter *.java).FullName
if ($tests) {
    & $javac --release 17 -encoding UTF-8 -classpath "$lib/*" -d "$work/tests" $tests
    if ($LASTEXITCODE) { throw 'Test compilation failed' }
    & $java -ea -classpath "$lib/*;$work/tests" dev.chipercu.l2.TestExport "$work/fixtures"
    if ($LASTEXITCODE) { throw 'Test failed' }
}
& $jar cMf build/L2Exporter.zip -C $work L2Exporter
if ($LASTEXITCODE) { throw 'ZIP packaging failed' }
Write-Host "Built build/L2Exporter.zip from $work"

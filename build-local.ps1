param([string[]]$Tasks = @('build'))
$ErrorActionPreference = 'Continue'
$savedOpts = $env:GRADLE_OPTS
$savedJavaOpts = $env:JAVA_TOOL_OPTIONS
$savedJavaHome = $env:JAVA_HOME
$savedPath = $env:PATH
Push-Location -LiteralPath $PSScriptRoot
try {
    $jdk25 = 'C:\Program Files\Java\jdk-25.0.3'
    if (Test-Path -LiteralPath (Join-Path $jdk25 'bin\java.exe')) {
        $env:JAVA_HOME = $jdk25
        $env:PATH = "$jdk25\bin;$savedPath"
    }
    if ($env:GRADLE_OPTS -match '^\s*-Dorg\.gradle\.java\.home=[^"]*\s[^"]*$') {
        $env:GRADLE_OPTS = $null
    }
    $extraJavaOpts = @()
    if ($savedJavaOpts) { $extraJavaOpts += $savedJavaOpts }
    if ($extraJavaOpts -join ' ' -notmatch 'jdk\.net\.unixdomain\.tmpdir=') {
        $extraJavaOpts += ('-Djdk.net.unixdomain.tmpdir=C:\mc-build-tcp-fallback\' + ('x' * 112))
    }
    if ($env:HTTPS_PROXY -and ($extraJavaOpts -join ' ') -notmatch 'https\.proxyHost=') {
        $route = [uri]$env:HTTPS_PROXY
        if ($route.Scheme -eq 'http' -and !$route.UserInfo) {
            $extraJavaOpts += "-Dhttps.proxyHost=$($route.Host)"
            $extraJavaOpts += "-Dhttps.proxyPort=$($route.Port)"
            $extraJavaOpts += "-Dhttp.proxyHost=$($route.Host)"
            $extraJavaOpts += "-Dhttp.proxyPort=$($route.Port)"
            $extraJavaOpts += '-Dhttp.nonProxyHosts=localhost|127.*'
        }
    }
    $env:JAVA_TOOL_OPTIONS = ($extraJavaOpts -join ' ').Trim()
    & .\gradlew.bat --console=plain @Tasks
    $buildExit = $LASTEXITCODE
} finally {
    Pop-Location
    $env:GRADLE_OPTS = $savedOpts
    $env:JAVA_TOOL_OPTIONS = $savedJavaOpts
    $env:JAVA_HOME = $savedJavaHome
    $env:PATH = $savedPath
}
exit $buildExit

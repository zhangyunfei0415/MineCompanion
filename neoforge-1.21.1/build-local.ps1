param([string[]]$Tasks = @('build'))
$ErrorActionPreference = 'Stop'
$savedOpts = $env:GRADLE_OPTS
$savedJavaOpts = $env:JAVA_TOOL_OPTIONS
Push-Location -LiteralPath $PSScriptRoot
try {
    # gradlew.bat splits unquoted -Dorg.gradle.java.home=C:\Program Files\... from the old setup.
    if ($env:GRADLE_OPTS -match '^\s*-Dorg\.gradle\.java\.home=[^"]*\s[^"]*$') {
        $env:GRADLE_OPTS = $null
    }
    if ($env:HTTPS_PROXY -and $env:JAVA_TOOL_OPTIONS -notmatch 'https\.proxyHost=') {
        $route = [uri]$env:HTTPS_PROXY
        if ($route.Scheme -eq 'http' -and !$route.UserInfo) {
            $env:JAVA_TOOL_OPTIONS = "$savedJavaOpts -Dhttps.proxyHost=$($route.Host) -Dhttps.proxyPort=$($route.Port) -Dhttp.proxyHost=$($route.Host) -Dhttp.proxyPort=$($route.Port) -Dhttp.nonProxyHosts=localhost|127.*"
        }
    }
    & .\gradlew.bat --console=plain @Tasks
    $buildExit = $LASTEXITCODE
} finally {
    Pop-Location
    $env:GRADLE_OPTS = $savedOpts
    $env:JAVA_TOOL_OPTIONS = $savedJavaOpts
}
exit $buildExit

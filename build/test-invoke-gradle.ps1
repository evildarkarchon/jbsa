<#
.SYNOPSIS
Verifies that build/invoke-gradle.ps1 retries only transient upstream download failures and fails closed otherwise.
#>
[CmdletBinding()]
param()

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$invokeGradle = Join-Path $PSScriptRoot 'invoke-gradle.ps1'
$tempDir = Join-Path $root ('target/invoke-gradle-test-' + [guid]::NewGuid().ToString('N'))
[void] [IO.Directory]::CreateDirectory($tempDir)

function New-FakeGradleWrapper {
    param(
        [Parameter(Mandatory = $true)]
        [string] $CaseDirectory,

        [Parameter(Mandatory = $true)]
        [hashtable[]] $Attempts
    )

    [void] [IO.Directory]::CreateDirectory($CaseDirectory)
    $stateFile = Join-Path $CaseDirectory 'attempt.txt'
    $argsFile = Join-Path $CaseDirectory 'args.txt'
    $specFile = Join-Path $CaseDirectory 'attempts.json'
    $Attempts | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath $specFile -Encoding utf8NoBOM

    $driverScript = Join-Path $CaseDirectory 'driver.ps1'
    @'
param(
    [Parameter(Mandatory = $true)]
    [string] $CaseDirectory,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]] $ForwardedArgs
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$stateFile = Join-Path $CaseDirectory 'attempt.txt'
$argsFile = Join-Path $CaseDirectory 'args.txt'
$specFile = Join-Path $CaseDirectory 'attempts.json'
$count = if (Test-Path -LiteralPath $stateFile) { [int] (Get-Content -Raw -LiteralPath $stateFile).Trim() } else { 0 }
$count++
Set-Content -LiteralPath $stateFile -Value $count -NoNewline -Encoding ascii
if ($null -ne $ForwardedArgs) {
    Set-Content -LiteralPath $argsFile -Value ($ForwardedArgs -join '|') -NoNewline -Encoding utf8NoBOM
}
$specs = @(Get-Content -Raw -LiteralPath $specFile | ConvertFrom-Json -AsHashtable)
$index = [Math]::Min($count - 1, $specs.Count - 1)
$spec = $specs[$index]
if ($spec.ContainsKey('stdout') -and -not [string]::IsNullOrEmpty($spec.stdout)) {
    [Console]::Out.WriteLine($spec.stdout)
}
if ($spec.ContainsKey('stderr') -and -not [string]::IsNullOrEmpty($spec.stderr)) {
    [Console]::Error.WriteLine($spec.stderr)
}
exit ([int] $spec.exitCode)
'@ | Set-Content -LiteralPath $driverScript -Encoding utf8NoBOM

    if ($IsWindows) {
        $wrapper = Join-Path $CaseDirectory 'fake-gradlew.cmd'
        $cmdContent = "@echo off`r`npwsh -NoLogo -NoProfile -NonInteractive -File `"$driverScript`" -CaseDirectory `"$CaseDirectory`" %*`r`nexit /b %ERRORLEVEL%`r`n"
        [IO.File]::WriteAllText($wrapper, $cmdContent, [Text.ASCIIEncoding]::new())
    }
    else {
        $wrapper = Join-Path $CaseDirectory 'fake-gradlew.sh'
        $shContent = "#!/usr/bin/env sh`nexec pwsh -NoLogo -NoProfile -NonInteractive -File `"$driverScript`" -CaseDirectory `"$CaseDirectory`" `"`$@`"`n"
        [IO.File]::WriteAllText($wrapper, $shContent, [Text.UTF8Encoding]::new($false))
        & chmod +x $wrapper
        if ($LASTEXITCODE -ne 0) {
            throw "Failed to mark $wrapper executable."
        }
    }

    return [pscustomobject]@{
        Wrapper = $wrapper
        StateFile = $stateFile
        ArgsFile = $argsFile
    }
}

function Assert-Equal {
    param(
        [Parameter(Mandatory = $true)] $Expected,
        [Parameter(Mandatory = $true)] $Actual,
        [Parameter(Mandatory = $true)] [string] $Message
    )
    if ($Expected -cne $Actual) {
        throw "$Message (expected '$Expected', got '$Actual')."
    }
}

try {
    # 1. Immediate success forwards arguments verbatim and runs once.
    $case1 = New-FakeGradleWrapper -CaseDirectory (Join-Path $tempDir 'success') -Attempts @(
        @{ exitCode = 0; stdout = 'BUILD SUCCESSFUL'; stderr = '' }
    )
    & $invokeGradle -GradleWrapper $case1.Wrapper -GradleArguments @('--no-daemon', ':jbsa:classes') -MaxAttempts 4 -InitialBackoffSeconds 0 -MaxJitterSeconds 0
    Assert-Equal 0 $LASTEXITCODE 'Immediate success should exit 0'
    Assert-Equal '1' (Get-Content -Raw -LiteralPath $case1.StateFile).Trim() 'Immediate success should invoke wrapper once'
    Assert-Equal '--no-daemon|:jbsa:classes' (Get-Content -Raw -LiteralPath $case1.ArgsFile) 'Arguments should be forwarded verbatim'

    # 2. Exact Maven Central HTTP 429 failure from CI run 47641382660 retries and succeeds on attempt 2.
    $maven429 = @"
FAILURE: Build failed with an exception.
> Could not get resource 'https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.0/kotlin-gradle-plugin-api-2.4.0.pom'.
   > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.0/kotlin-gradle-plugin-api-2.4.0.pom'. Received status code 429 from server: Too Many Requests
"@
    $case2 = New-FakeGradleWrapper -CaseDirectory (Join-Path $tempDir 'retry-429') -Attempts @(
        @{ exitCode = 1; stdout = ''; stderr = $maven429 },
        @{ exitCode = 0; stdout = 'BUILD SUCCESSFUL'; stderr = '' }
    )
    & $invokeGradle -GradleWrapper $case2.Wrapper -GradleArguments @('--no-daemon', ':jbsa:classes') -MaxAttempts 4 -InitialBackoffSeconds 0 -MaxJitterSeconds 0
    Assert-Equal 0 $LASTEXITCODE 'Transient 429 followed by success should exit 0'
    Assert-Equal '2' (Get-Content -Raw -LiteralPath $case2.StateFile).Trim() 'Transient 429 should retry once and succeed'

    # 3. Persistent wrapper HTTP 429 exhausts MaxAttempts and returns nonzero exit code.
    $wrapper429 = 'Exception in thread "main" java.io.IOException: Server returned HTTP response code: 429 for URL: https://services.gradle.org/distributions/gradle-9.7.1-bin.zip'
    $case3 = New-FakeGradleWrapper -CaseDirectory (Join-Path $tempDir 'exhaust-wrapper-429') -Attempts @(
        @{ exitCode = 1; stdout = ''; stderr = $wrapper429 }
    )
    & $invokeGradle -GradleWrapper $case3.Wrapper -GradleArguments @('--no-daemon', ':jbsa:classes') -MaxAttempts 3 -InitialBackoffSeconds 0 -MaxJitterSeconds 0
    Assert-Equal 1 $LASTEXITCODE 'Exhausted transient 429 should preserve nonzero exit code'
    Assert-Equal '3' (Get-Content -Raw -LiteralPath $case3.StateFile).Trim() 'Persistent transient 429 should stop at MaxAttempts'

    # 4. Transient 503 and transport Connection reset both retry.
    $case4 = New-FakeGradleWrapper -CaseDirectory (Join-Path $tempDir 'retry-503-reset') -Attempts @(
        @{ exitCode = 1; stdout = ''; stderr = 'Could not GET https://repo.maven.apache.org/maven2/foo.pom. Received status code 503 from server: Service Unavailable' },
        @{ exitCode = 1; stdout = ''; stderr = "Could not GET 'https://repo.maven.apache.org/maven2/foo.jar': Connection reset" },
        @{ exitCode = 0; stdout = 'BUILD SUCCESSFUL'; stderr = '' }
    )
    & $invokeGradle -GradleWrapper $case4.Wrapper -GradleArguments @('--no-daemon', 'verify') -MaxAttempts 4 -InitialBackoffSeconds 0 -MaxJitterSeconds 0
    Assert-Equal 0 $LASTEXITCODE 'Transient 503 and Connection reset should recover'
    Assert-Equal '3' (Get-Content -Raw -LiteralPath $case4.StateFile).Trim() 'Should succeed on third attempt'

    # 5. Non-transient compilation or test failure must NOT retry.
    $case5 = New-FakeGradleWrapper -CaseDirectory (Join-Path $tempDir 'compile-failure') -Attempts @(
        @{ exitCode = 1; stdout = ''; stderr = 'Execution failed for task :jbsa:compileJava. Compilation failed; see the compiler output below.' }
    )
    & $invokeGradle -GradleWrapper $case5.Wrapper -GradleArguments @('--no-daemon', ':jbsa:classes') -MaxAttempts 4 -InitialBackoffSeconds 0 -MaxJitterSeconds 0
    Assert-Equal 1 $LASTEXITCODE 'Compilation failure must exit 1'
    Assert-Equal '1' (Get-Content -Raw -LiteralPath $case5.StateFile).Trim() 'Compilation failure must never retry'

    # 6. Dependency verification failure must fail closed even if a 429 string appears in output.
    $case6 = New-FakeGradleWrapper -CaseDirectory (Join-Path $tempDir 'verification-failure') -Attempts @(
        @{ exitCode = 1; stdout = ''; stderr = "Dependency verification failed for configuration ':classpath'`nReceived status code 429 from server" }
    )
    & $invokeGradle -GradleWrapper $case6.Wrapper -GradleArguments @('--no-daemon', ':jbsa:classes') -MaxAttempts 4 -InitialBackoffSeconds 0 -MaxJitterSeconds 0
    Assert-Equal 1 $LASTEXITCODE 'Dependency verification failure must exit 1'
    Assert-Equal '1' (Get-Content -Raw -LiteralPath $case6.StateFile).Trim() 'Dependency verification failure must never retry'

    # 7. Wrapper checksum verification failure must fail closed.
    $case7 = New-FakeGradleWrapper -CaseDirectory (Join-Path $tempDir 'wrapper-checksum-failure') -Attempts @(
        @{ exitCode = 1; stdout = ''; stderr = 'Verification of Gradle distribution failed! Expected SHA-256 mismatch.' }
    )
    & $invokeGradle -GradleWrapper $case7.Wrapper -GradleArguments @('--no-daemon', ':jbsa:classes') -MaxAttempts 4 -InitialBackoffSeconds 0 -MaxJitterSeconds 0
    Assert-Equal 1 $LASTEXITCODE 'Wrapper checksum failure must exit 1'
    Assert-Equal '1' (Get-Content -Raw -LiteralPath $case7.StateFile).Trim() 'Wrapper checksum failure must never retry'

    Write-Output 'Invoke-Gradle retry checks passed.'
}
finally {
    if (Test-Path -LiteralPath $tempDir) {
        Remove-Item -LiteralPath $tempDir -Recurse -Force
    }
}

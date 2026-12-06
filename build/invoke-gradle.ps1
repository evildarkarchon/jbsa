<#
.SYNOPSIS
Runs the checked-in Gradle wrapper with bounded retry on transient upstream download failures.

.PARAMETER GradleArguments
Arguments passed verbatim to the Gradle wrapper.

.PARAMETER GradleWrapper
Optional path to the Gradle wrapper executable. Defaults to the repository's gradlew(.bat).

.PARAMETER MaxAttempts
Maximum number of attempts. Non-transient failures and checksum errors never retry.

.PARAMETER InitialBackoffSeconds
Base backoff delay in seconds before the first retry; subsequent retries double this delay.

.PARAMETER MaxJitterSeconds
Upper bound for random jitter added to each retry delay to avoid synchronized CI retry bursts.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string[]] $GradleArguments,

    [string] $GradleWrapper,

    [ValidateRange(1, 10)]
    [int] $MaxAttempts = 4,

    [ValidateRange(0, 300)]
    [int] $InitialBackoffSeconds = 15,

    [ValidateRange(0, 60)]
    [int] $MaxJitterSeconds = 5
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Test-TransientGradleDownloadFailure {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)]
        [AllowEmptyString()]
        [string] $Output
    )

    if ([string]::IsNullOrWhiteSpace($Output)) {
        return $false
    }

    # Verification and checksum mismatches are security/integrity failures and must always fail closed.
    if ($Output -match '(?i)Dependency verification failed' -or
        $Output -match '(?i)Verification of Gradle distribution failed' -or
        $Output -match '(?i)(checksum|sha-?256).{0,60}(mismatch|failed|verification)') {
        return $false
    }

    if ($Output -match '(?i)Received status code (429|502|503|504) from server') {
        return $true
    }

    if ($Output -match '(?i)Server returned HTTP response code: (429|502|503|504) for URL:\s*https://') {
        return $true
    }

    $hasTransportContext =
        ($Output -match "(?i)Could not (GET|HEAD|get resource) 'https://") -or
        ($Output -match '(?i)Downloading https://services\.gradle\.org/distributions/')
    if ($hasTransportContext -and
        $Output -match '(?i)(Too Many Requests|Connection reset|Read timed out|Connect timed out|Remote host terminated the handshake|Premature end of Content-Length|NoHttpResponseException|SocketTimeoutException)') {
        return $true
    }

    return $false
}

$reactorRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
if ([string]::IsNullOrWhiteSpace($GradleWrapper)) {
    $GradleWrapper = Join-Path $reactorRoot $(if ($IsWindows) { 'gradlew.bat' } else { 'gradlew' })
}

$exitCode = 0
for ($attempt = 1; $attempt -le $MaxAttempts; $attempt++) {
    $outputLines = [System.Collections.Generic.List[string]]::new()
    $previousErrorActionPreference = $ErrorActionPreference
    $hasNativePreference = Test-Path 'Variable:\PSNativeCommandUseErrorActionPreference'
    if ($hasNativePreference) {
        $previousNativePreference = $PSNativeCommandUseErrorActionPreference
        $PSNativeCommandUseErrorActionPreference = $false
    }
    $ErrorActionPreference = 'Continue'
    try {
        $global:LASTEXITCODE = 0
        & $GradleWrapper @GradleArguments 2>&1 | ForEach-Object {
            if ($_ -is [System.Management.Automation.ErrorRecord]) {
                $text = $_.ToString()
                $outputLines.Add($text)
                [Console]::Error.WriteLine($text)
            }
            else {
                $text = [string] $_
                $outputLines.Add($text)
                [Console]::Out.WriteLine($text)
            }
        }
        $exitCode = if ($null -ne $LASTEXITCODE) { [int] $LASTEXITCODE } else { 0 }
    }
    finally {
        $ErrorActionPreference = $previousErrorActionPreference
        if ($hasNativePreference) {
            $PSNativeCommandUseErrorActionPreference = $previousNativePreference
        }
    }

    if ($exitCode -eq 0) {
        exit 0
    }

    $combinedOutput = [string]::Join("`n", $outputLines)
    if ($attempt -ge $MaxAttempts -or -not (Test-TransientGradleDownloadFailure -Output $combinedOutput)) {
        exit $exitCode
    }

    $baseDelay = $InitialBackoffSeconds * [int] [Math]::Pow(2, $attempt - 1)
    $jitter = if ($MaxJitterSeconds -gt 0) { Get-Random -Minimum 0 -Maximum ($MaxJitterSeconds + 1) } else { 0 }
    $delaySeconds = $baseDelay + $jitter
    [Console]::Error.WriteLine(
        "Transient upstream download error detected (attempt $attempt/$MaxAttempts); retrying Gradle in ${delaySeconds}s..."
    )
    if ($delaySeconds -gt 0) {
        Start-Sleep -Seconds $delaySeconds
    }
}

exit $exitCode

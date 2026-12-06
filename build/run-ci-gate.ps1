<#
.SYNOPSIS
Runs one deterministic JBSA build gate through the authoritative Gradle implementation.

.PARAMETER Gate
The compile, unit, architecture, formatting, or Assurance v2 conformance gate to run.

.PARAMETER MaxAttempts
Maximum Gradle attempts when a transient upstream HTTP download failure (such as HTTP 429) occurs.
Defaults to 4 in GitHub Actions and 1 locally.

.NOTES
These gates produce hosted build evidence only. They do not perform or claim Release Qualification.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('compile', 'unit', 'architecture', 'formatting', 'conformance')]
    [string] $Gate,

    [ValidateRange(1, 10)]
    [int] $MaxAttempts = $(if ($env:GITHUB_ACTIONS -ceq 'true') { 4 } else { 1 })
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$reactorRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$gradleWrapper = Join-Path $reactorRoot $(if ($IsWindows) { 'gradlew.bat' } else { 'gradlew' })

$gradleArguments = switch ($Gate) {
    'compile' {
        @('--no-daemon', ':jbsa:classes', ':jbsa-cli:classes', ':jbsa-test-support:classes', ':jbsa-conformance-tests:classes', ':jbsa-benchmarks:classes')
    }
    'unit' {
        @('--no-daemon', ':jbsa:test', ':jbsa-cli:test', ':jbsa-test-support:test', ':jbsa-conformance-tests:test', ':jbsa-benchmarks:test')
    }
    'architecture' { @('--no-daemon', ':jbsa-conformance-tests:architectureTest') }
    'formatting' { @('--no-daemon', 'spotlessCheck') }
    'conformance' { @('--no-daemon', ':jbsa-conformance-tests:automatedAssurance') }
}

Push-Location $reactorRoot
try {
    if ($Gate -eq 'conformance') {
        $selection = Join-Path $reactorRoot 'target/assurance/selection.json'
        $tier = if ($env:GITHUB_EVENT_NAME -ceq 'pull_request') { 'affected' } else { 'full' }
        $selectionArguments = @(
            'build/assurance/plan.py',
            'select',
            'tests/assurance/plan.json',
            '--output',
            $selection,
            '--tier',
            $tier,
            '--environment',
            'hosted'
        )
        if ($tier -ceq 'affected') {
            if ($env:JBSA_BASE_REVISION -cnotmatch '^[0-9a-f]{40}$') {
                throw 'Pull-request assurance selection requires an exact base revision.'
            }
            $changedPaths = @(git diff --name-only "$($env:JBSA_BASE_REVISION)...HEAD")
            if ($LASTEXITCODE -ne 0) {
                throw 'Unable to determine Assurance v2 impact from the pull-request base.'
            }
            # A large PR can exceed Windows process argument limits when each path is passed separately.
            $changedFile = Join-Path $reactorRoot 'target/assurance/changed-paths.json'
            [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($changedFile)) | Out-Null
            $changedJson = ConvertTo-Json -InputObject $changedPaths -Compress
            [IO.File]::WriteAllText($changedFile, "$changedJson`n", [Text.UTF8Encoding]::new($false))
            $selectionArguments += @('--changed-file', $changedFile)
        }
        & python @selectionArguments
        if ($LASTEXITCODE -ne 0) {
            throw 'Assurance v2 impact selection failed.'
        }
        $gradleArguments += "-PjbsaAssuranceSelection=$selection"
    }

    $invokeGradle = Join-Path $PSScriptRoot 'invoke-gradle.ps1'
    & $invokeGradle -GradleWrapper $gradleWrapper -GradleArguments $gradleArguments -MaxAttempts $MaxAttempts
    if ($LASTEXITCODE -ne 0) {
        throw "The $Gate Gradle gate failed with exit code $LASTEXITCODE."
    }
}
finally {
    Pop-Location
}

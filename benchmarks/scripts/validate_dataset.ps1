param(
    [string]$DatasetPath = "benchmarks/test_cases.json",
    [string]$SchemaPath = "benchmarks/test_cases.schema.json",
    [switch]$WriteManifest
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if (-not (Test-Path $DatasetPath)) { throw "Missing dataset: $DatasetPath" }
if (-not (Test-Path $SchemaPath)) { throw "Missing schema: $SchemaPath" }

$schema = Get-Content -Raw -Encoding UTF8 $SchemaPath | ConvertFrom-Json
$data = Get-Content -Raw -Encoding UTF8 $DatasetPath | ConvertFrom-Json

$allowedCategories = @($schema.properties.cases.items.properties.category.enum)
$allowedRegimes = @($schema.properties.cases.items.properties.eligible_regimes.items.enum)
$allowedRoutes = @($schema.properties.cases.items.properties.expected_primary_route.enum)
$allowedPrivacy = @($schema.properties.cases.items.properties.expected_privacy_behavior.enum)
$allowedOutcomes = @($schema.properties.cases.items.properties.expected_functional_outcome.enum)
$allowedEnvs = @($schema.properties.cases.items.properties.required_environment.enum)
$allowedModes = @($schema.properties.cases.items.properties.verification_mode.enum)

if ($data.schema_version -ne "1.0.0") { throw "Invalid schema_version: $($data.schema_version)" }
if ($data.total_cases -ne 100) { throw "Expected total_cases=100, got $($data.total_cases)" }
if ($data.cases.Count -ne 100) { throw "Expected 100 cases, got $($data.cases.Count)" }

$seenIds = New-Object System.Collections.Generic.HashSet[string]
$catCounts = @{}
foreach ($c in $allowedCategories) { $catCounts[$c] = 0 }

$secretPattern = '(AIza[0-9A-Za-z\-_]{20,}|sk-[0-9A-Za-z]{20,}|ghp_[0-9A-Za-z]{20,}|-----BEGIN .*PRIVATE KEY-----)'

foreach ($case in $data.cases) {
    if ($case.id -notmatch '^FN-[A-Z]{2}-\d{2}$') { throw "Invalid case ID format: $($case.id)" }
    if (-not $seenIds.Add($case.id)) { throw "Duplicate case ID: $($case.id)" }
    if ($allowedCategories -notcontains $case.category) { throw "Invalid category $($case.category) in $($case.id)" }
    $catCounts[$case.category]++

    if ($allowedRoutes -notcontains $case.expected_primary_route) { throw "Invalid primary route in $($case.id)" }
    foreach ($alt in $case.acceptable_alternative_routes) {
        if ($allowedRoutes -notcontains $alt) { throw "Invalid alt route in $($case.id)" }
    }
    foreach ($reg in $case.eligible_regimes) {
        if ($allowedRegimes -notcontains $reg) { throw "Invalid regime in $($case.id)" }
    }
    if ($case.eligible_regimes.Count -lt 1) { throw "Empty eligible_regimes in $($case.id)" }
    if ($allowedPrivacy -notcontains $case.expected_privacy_behavior) { throw "Invalid privacy_behavior in $($case.id)" }
    if ($allowedOutcomes -notcontains $case.expected_functional_outcome) { throw "Invalid outcome in $($case.id)" }
    if ($allowedEnvs -notcontains $case.required_environment) { throw "Invalid environment in $($case.id)" }
    if ($allowedModes -notcontains $case.verification_mode) { throw "Invalid verification_mode in $($case.id)" }

    $serializedCase = ($case | ConvertTo-Json -Depth 6 -Compress)
    if ($serializedCase -match $secretPattern) {
        throw "Potential secret pattern detected in synthetic case $($case.id)"
    }
}

foreach ($cat in $allowedCategories) {
    if ($catCounts[$cat] -le 0) { throw "Category missing cases: $cat" }
    $declared = $data.category_counts.$cat
    if ($declared -ne $catCounts[$cat]) {
        throw "category_counts mismatch for ${cat}: declared=$declared actual=$($catCounts[$cat])"
    }
}

$datasetHash = (Get-FileHash -Algorithm SHA256 $DatasetPath).Hash.ToLowerInvariant()
$schemaHash = (Get-FileHash -Algorithm SHA256 $SchemaPath).Hash.ToLowerInvariant()

# Complete non-secret working-tree manifest (includes tracked + untracked sources, tests,
# manifests, resources, Gradle build/wrapper config, Room schemas, and benchmark definitions).
$repoRoot = (Get-Location).Path
$candidateRoots = @(
    "build.gradle.kts",
    "settings.gradle.kts",
    "gradle.properties",
    "gradlew",
    "gradlew.bat",
    "gradle",
    "app/build.gradle.kts",
    "app/proguard-rules.pro",
    "app/src",
    "app/schemas",
    "benchmarks/README.md",
    "benchmarks/test_cases.json",
    "benchmarks/test_cases.schema.json",
    "benchmarks/evaluation_protocol.md",
    "benchmarks/metric_definitions.md",
    "benchmarks/scripts"
)
$excludedRegex = '(google-services\.json$|local\.properties$|\.env(\.|$)|\.keystore$|\.jks$|\.p12$|\.pem$|\.key$|\.litertlm$)'
$sourceFiles = New-Object System.Collections.Generic.List[System.IO.FileInfo]
foreach ($entry in $candidateRoots) {
    if (Test-Path $entry -PathType Leaf) {
        $fi = Get-Item $entry
        if ($fi.Name -notmatch $excludedRegex) { $sourceFiles.Add($fi) }
    } elseif (Test-Path $entry -PathType Container) {
        Get-ChildItem -Path $entry -Recurse -File | ForEach-Object {
            if ($_.FullName -notmatch $excludedRegex) { $sourceFiles.Add($_) }
        }
    }
}
$sortedFiles = $sourceFiles | Sort-Object { $_.FullName.Substring($repoRoot.Length + 1).Replace('\', '/') } -Unique
$manifestLines = foreach ($f in $sortedFiles) {
    $rel = $f.FullName.Substring($repoRoot.Length + 1).Replace('\', '/')
    $fh = (Get-FileHash -Algorithm SHA256 $f.FullName).Hash.ToLowerInvariant()
    "$fh  $rel"
}
$manifestBytes = [System.Text.Encoding]::UTF8.GetBytes(($manifestLines -join "`n"))
$sha256 = [System.Security.Cryptography.SHA256]::Create()
$manifestHashBytes = $sha256.ComputeHash($manifestBytes)
$sourceManifestHash = ([BitConverter]::ToString($manifestHashBytes)).Replace("-", "").ToLowerInvariant()

if ($WriteManifest) {
    $manifestPath = "benchmarks/source_manifest.sha256"
    [System.IO.File]::WriteAllText($manifestPath, ($manifestLines -join "`n") + "`n", (New-Object System.Text.UTF8Encoding($false)))
}

$debugApk = "app/build/outputs/apk/debug/app-debug.apk"
$testApk = "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
$debugApkHash = if (Test-Path $debugApk) { (Get-FileHash -Algorithm SHA256 $debugApk).Hash.ToLowerInvariant() } else { "NOT_BUILT" }
$testApkHash = if (Test-Path $testApk) { (Get-FileHash -Algorithm SHA256 $testApk).Hash.ToLowerInvariant() } else { "NOT_BUILT" }
$gitHead = (git rev-parse HEAD).Trim()
$dirtyCount = @(git status --short).Count

Write-Host "VALIDATION_STATUS=PASS"
Write-Host "TOTAL_CASES=$($data.cases.Count)"
Write-Host "CATEGORIES_COVERED=$($allowedCategories.Count)"
Write-Host "DATASET_SHA256=$datasetHash"
Write-Host "SCHEMA_SHA256=$schemaHash"
Write-Host "SOURCE_MANIFEST_SHA256=$sourceManifestHash"
Write-Host "SOURCE_MANIFEST_FILE_COUNT=$($sortedFiles.Count)"
Write-Host "DEBUG_APK_SHA256=$debugApkHash"
Write-Host "ANDROID_TEST_APK_SHA256=$testApkHash"
Write-Host "GIT_HEAD=$gitHead"
Write-Host "GIT_DIRTY_ENTRIES=$dirtyCount"

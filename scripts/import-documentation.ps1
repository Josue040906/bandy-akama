# Publishes a documentation folder: the Markdown files listed in its documents.json.
# Pure ASCII on purpose: Windows PowerShell 5.1 then reads it whatever its encoding.
param(
    [Parameter(Mandatory = $true)]
    [string]$Folder,
    # The free Gemini tier limits the texts per minute: wait, then finish the missing vectors.
    [int]$QuotaWaitSeconds = 61
)

$ErrorActionPreference = 'Stop'

$bandyApiUrl = $env:BANDY_API_URL
if ([string]::IsNullOrWhiteSpace($bandyApiUrl)) {
    $bandyApiUrl = 'http://localhost:8090'
}

$registrationKey = $env:BANDY_REGISTRATION_KEY
if ([string]::IsNullOrWhiteSpace($registrationKey)) {
    $environmentFile = Join-Path (Split-Path -Parent $PSScriptRoot) '.env'
    if (Test-Path -LiteralPath $environmentFile) {
        $keyLine = Get-Content -LiteralPath $environmentFile |
            Where-Object { $_ -match '^\s*BANDY_REGISTRATION_KEY\s*=' } |
            Select-Object -First 1
        if ($keyLine) {
            $registrationKey = ($keyLine -split '=', 2)[1].Trim().Trim('"').Trim("'")
        }
    }
}
if ([string]::IsNullOrWhiteSpace($registrationKey)) {
    $secureKey = Read-Host -Prompt 'Enter BANDY_REGISTRATION_KEY (input is hidden)' -AsSecureString
    $pointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureKey)
    try {
        $registrationKey = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($pointer)
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($pointer)
    }
}
if ([string]::IsNullOrWhiteSpace($registrationKey)) {
    throw 'BANDY_REGISTRATION_KEY cannot be blank.'
}

$listPath = Join-Path $Folder 'documents.json'
if (-not (Test-Path -LiteralPath $listPath)) {
    throw "documents.json not found in $Folder"
}
# Assigned first: PowerShell 5.1 emits a JSON array as one object.
$parsedList = Get-Content -LiteralPath $listPath -Raw -Encoding UTF8 | ConvertFrom-Json
$documents = @($parsedList)
$headers = @{ 'X-Bandy-Registration-Key' = $registrationKey }
$baseUri = $bandyApiUrl.TrimEnd('/') + '/api/documentation'

function Publish-Document($entry) {
    $body = [ordered]@{}
    foreach ($property in $entry.PSObject.Properties) {
        if (@('code', 'file') -notcontains $property.Name) {
            $body[$property.Name] = $property.Value
        }
    }
    $body.content = [IO.File]::ReadAllText((Join-Path (Resolve-Path -LiteralPath $Folder).ProviderPath $entry.file), [Text.Encoding]::UTF8)
    $request = @{
        Uri = "$baseUri/$($entry.code)"
        Method = 'Put'
        Headers = $headers
        TimeoutSec = 120
        UseBasicParsing = $true
        ContentType = 'application/json; charset=utf-8'
        Body = [Text.Encoding]::UTF8.GetBytes(($body | ConvertTo-Json -Depth 5))
    }
    try {
        $response = Invoke-WebRequest @request
    } catch {
        $status = if ($_.Exception.Response) { [int]$_.Exception.Response.StatusCode } else { 'unavailable' }
        throw "Import of $($entry.code) failed (HTTP $status). Check its entry in documents.json and the Bandy logs."
    }
    return ([Text.Encoding]::UTF8.GetString($response.RawContentStream.ToArray()) | ConvertFrom-Json)
}

$pending = $documents
for ($attempt = 1; $attempt -le 3 -and $pending.Count -gt 0; $attempt++) {
    if ($attempt -gt 1) {
        Write-Output "$($pending.Count) document(s) without all their vectors: waiting $QuotaWaitSeconds s (Gemini quota)."
        Start-Sleep -Seconds $QuotaWaitSeconds
    }
    $incomplete = @()
    foreach ($entry in $pending) {
        $result = Publish-Document $entry
        Write-Output "Published: $($result.code) ($($result.passages) passages, $($result.withoutVector) without vector)"
        if ($result.withoutVector -gt 0) {
            $incomplete += $entry
        }
    }
    $pending = $incomplete
}
if ($pending.Count -gt 0) {
    Write-Output 'Some passages have no vector: they are found by their words only. Run this script again later.'
}

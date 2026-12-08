param(
    [Parameter(Mandatory = $true)][string]$Tool,
    [string]$Args = '{}',
    [int]$Port = 18081
)

$payload = @{
    jsonrpc = '2.0'
    id      = 1
    method  = 'tools/call'
    params  = @{
        name      = $Tool
        arguments = ($Args | ConvertFrom-Json)
    }
} | ConvertTo-Json -Depth 20 -Compress

$bytes = [Text.Encoding]::UTF8.GetBytes($payload)
try {
    $r = Invoke-WebRequest -Uri "http://127.0.0.1:$Port/mcp" -Method Post `
        -ContentType 'application/json; charset=utf-8' -Body $bytes -UseBasicParsing -TimeoutSec 20
    $j = $r.Content | ConvertFrom-Json
    if ($j.error) { "ERROR: " + ($j.error | ConvertTo-Json -Depth 6 -Compress) }
    elseif ($j.result.content) { $j.result.content[0].text }
    else { $r.Content }
}
catch {
    "CALL FAILED: " + $_.Exception.Message
}

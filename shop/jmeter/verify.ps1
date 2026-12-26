# JMeter can exit 0 after a failed setUp or tearDown. Validate all three outputs.
param(
    [Parameter(Mandatory)][string]$Directory,
    [ValidateRange(0, 100)][decimal]$MinPaidPercent = 0
)
$ErrorActionPreference = 'Stop'
$check = Get-Content -LiteralPath "$Directory/check.json" -Raw -Encoding UTF8 | ConvertFrom-Json
$dashboard = Get-Content -LiteralPath "$Directory/html/statistics.json" -Raw -Encoding UTF8 | ConvertFrom-Json
if (!(Test-Path -LiteralPath "$Directory/html/index.html" -PathType Leaf) -or
    (Select-String -LiteralPath "$Directory/jmeter.log" -Pattern '\sERROR\s' -Quiet)) {
    throw "Missing dashboard or JMeter errors in $Directory"
}

$sale = $check.flash_sale
$db = $check.sale_reconciliation
if ($check.engine -ne 'jmeter' -or !$check.ok -or !$check.ledger.ok -or !$check.money.ok -or
    !$check.reservations.ok -or !$db.consistent -or $db.queued -ne 0 -or $db.returns_pending -ne 0 -or
    $sale.accepted -le 0 -or $sale.accepted -ne ([int]$db.orders.PAID + [int]$db.orders.CANCELLED) -or
    $sale.paid_orders -ne [int]$db.orders.PAID -or $sale.sale_id -ne $db.sale.sale_id -or
    $check.duplicates.same_order -ne $check.requests.duplicate -or $check.failures.Count -gt 0) {
    throw "Reconciliation failed in $Directory/check.json"
}

$counts = @{'202 QUEUED'=0; '200 REPLAY'=0; '409 SOLD_OUT'=0; '429 FLASH_SALE_BUSY'=0}
Import-Csv -LiteralPath "$Directory/samples.jtl" -Encoding UTF8 | ForEach-Object {
    if ($_.success -ne 'true' -or !$counts.ContainsKey($_.label) -or
        $_.responseCode -ne $_.label.Substring(0, 3) -or !$_.URL.EndsWith("/flash-sales/$($sale.sale_id)/orders")) {
        throw "Invalid sample $($_.timeStamp) $($_.label) in $Directory/samples.jtl"
    }
    $counts[$_.label]++
}
foreach ($label in $counts.Keys) {
    $code = $label.Substring(0, 3)
    if ($counts[$label] -ne [int]$check.http_statuses.$code -or
        $counts[$label] -ne [int]$dashboard.$label.sampleCount) {
        throw "Counts disagree for $label in $Directory"
    }
}
if ($dashboard.Total.errorCount -ne 0 -or $dashboard.Total.sampleCount -ne ($check.requests.original + $check.requests.duplicate) -or
    $counts['202 QUEUED'] -ne $sale.accepted -or $counts['200 REPLAY'] -ne $check.requests.duplicate) {
    throw "Sample totals disagree in $Directory"
}
# A valid 429 or 409 is still a failed purchase. Replays don't represent new buyers.
$buyers = [long]$check.requests.original
$paid = [long]$sale.paid_orders
if ($buyers -le 0 -or $paid -lt 0 -or $paid -gt $buyers) { throw "Invalid buyer counts in $Directory" }
$rate = [decimal]100 * $paid / $buyers
Write-Output ("Paid rate: {0:F3}% ({1}/{2} original buyers), HTTP throughput: {3:F2} req/s" -f
    $rate, $paid, $buyers, $dashboard.Total.throughput)
if ($rate -lt $MinPaidPercent) {
    throw "Paid rate below $MinPaidPercent% in $Directory ($paid/$buyers original buyers)"
}
Write-Output "Verified $($dashboard.Total.sampleCount) samples, $($sale.accepted) accepted, $paid paid. Dashboard: $Directory/html/index.html"

$ErrorActionPreference = 'Stop'
$word = $null
$document = $null
$dontSave = 0
$missing = [Type]::Missing
$updateLinks = $null
$updateFields = $null
$printLinks = $null
try {
    $word = New-Object -ComObject Word.Application
    $word.Visible = $false
    $word.DisplayAlerts = 0
    $word.AutomationSecurity = 3
    $updateLinks = $word.Options.UpdateLinksAtOpen
    $updateFields = $word.Options.UpdateFieldsAtPrint
    $printLinks = $word.Options.UpdateLinksAtPrint
    $word.Options.UpdateLinksAtOpen = $false
    $word.Options.UpdateFieldsAtPrint = $false
    $word.Options.UpdateLinksAtPrint = $false
    $document = $word.Documents.Open($env:RESUME_PREVIEW_INPUT, $false, $true, $false,
        $missing, $missing, $false, $missing, $missing, $missing, $missing, $false)
    $document.ExportAsFixedFormat($env:RESUME_PREVIEW_OUTPUT, 17)
} finally {
    try {
        if ($null -ne $document) { $document.Close([ref] $dontSave) }
    } finally {
        if ($null -ne $word) {
            try {
                if ($null -ne $updateLinks) { $word.Options.UpdateLinksAtOpen = $updateLinks }
                if ($null -ne $updateFields) { $word.Options.UpdateFieldsAtPrint = $updateFields }
                if ($null -ne $printLinks) { $word.Options.UpdateLinksAtPrint = $printLinks }
            } finally {
                $word.Quit([ref] $dontSave)
            }
        }
    }
}

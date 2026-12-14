param(
    [string]$TargetDir = "$PSScriptRoot\..\models\paraphrase-multilingual-MiniLM-L12-v2"
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
New-Item -ItemType Directory -Force -Path $TargetDir | Out-Null

$files = @(
    @{
        Name = "model_quantized.onnx"
        Url  = "https://huggingface.co/Xenova/paraphrase-multilingual-MiniLM-L12-v2/resolve/main/onnx/model_quantized.onnx"
    },
    @{
        Name = "tokenizer.json"
        Url  = "https://huggingface.co/Xenova/paraphrase-multilingual-MiniLM-L12-v2/resolve/main/tokenizer.json"
    }
)

foreach ($file in $files) {
    $dest = Join-Path $TargetDir $file.Name
    if (Test-Path $dest) {
        Write-Host "Ja existe: $dest (pulando)"
        continue
    }
    Write-Host "Baixando $($file.Name)..."
    Invoke-WebRequest -Uri $file.Url -OutFile $dest
    Write-Host "Salvo em: $dest"
}

Write-Host "Modelo ONNX pronto em: $((Resolve-Path $TargetDir).Path)"

$ErrorActionPreference='Stop'
$runtime=Join-Path $env:LOCALAPPDATA 'ai.deepseek.dsh.desktop\node'
$dshHome=if($env:DSH_HOME){$env:DSH_HOME}else{Join-Path $HOME '.dsh'}
$profileDir=Join-Path $dshHome 'profiles\web'
if(!(Test-Path -LiteralPath "$profileDir\package.json")){throw 'Start DSH Desktop once before installation.'}
$dest=Join-Path $profileDir 'campusflow-local'
New-Item -Path $dest -ItemType Directory -Force | Out-Null
foreach($name in 'package.json','cordis.patch.yml','index.mjs'){
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $name) -Destination (Join-Path $dest $name)
}
Push-Location $profileDir
try {
    & "$runtime\dsh.cmd" plugin --profile web add 'file:./campusflow-local' -w --offline --ignore-scripts
    if($LASTEXITCODE){throw 'DSH installation failed.'}
    $found=& "$runtime\dsh.cmd" --profile web --dump-config | Select-String '^\s*name: dsh-campusflow\s*$'
    if(!$found){throw 'CampusFlow missing in composed DSH profile.'}
    Write-Host 'CampusFlow installed. Restart DSH Desktop.'
} finally {
    Pop-Location
}

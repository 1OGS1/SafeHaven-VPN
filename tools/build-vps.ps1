$ErrorActionPreference = 'Stop'
$project = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$nodeArchive = Join-Path $project '.deps/node-v24.22.3-linux-x64.tar.xz'
$checksumFile = Join-Path $PSScriptRoot 'node.sha256'
$expected = (Get-Content -LiteralPath $checksumFile -Raw).Trim().Split()[0]
if ((Get-FileHash -LiteralPath $nodeArchive -Algorithm SHA256).Hash -ne $expected) {
    throw 'The Node.js archive does not match the recorded SHA-256.'
}
$staging = Join-Path $project ('.deps/vps-stage-' + [Guid]::NewGuid().ToString('N'))
$bundle = Join-Path $staging 'myvpn-vps'
$server = Join-Path $bundle 'server'
New-Item -ItemType Directory -Path $server -Force | Out-Null
Copy-Item -LiteralPath $nodeArchive -Destination $bundle
Copy-Item -LiteralPath $checksumFile -Destination (Join-Path $bundle 'node.sha256')
$utf8 = [Text.UTF8Encoding]::new($false)
foreach ($name in 'install.sh','myvpn.service') {
    $value = Get-Content -LiteralPath (Join-Path $project "deploy/$name") -Raw
    [IO.File]::WriteAllText((Join-Path $bundle $name), $value.Replace("`r`n", "`n"), $utf8)
}
foreach ($name in 'main.mjs','panel.mjs','quota.mjs','.env.example') {
    $value = Get-Content -LiteralPath (Join-Path $project "server/$name") -Raw
    [IO.File]::WriteAllText((Join-Path $server $name), $value.Replace("`r`n", "`n"), $utf8)
}
$archive = Join-Path $project 'releases/SafeHavenVPN-VPS.tar.gz'
New-Item -ItemType Directory -Path (Split-Path -Parent $archive) -Force | Out-Null
& tar.exe -czf $archive -C $staging 'myvpn-vps'
if ($LASTEXITCODE -ne 0) { throw 'VPS package creation failed.' }
Get-Item -LiteralPath $archive

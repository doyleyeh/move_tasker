# Dot-source this file in the PowerShell session running Gradle. Use -Initialize on the first run.
param([switch]$Initialize)

$signingDir = Join-Path $env:LOCALAPPDATA 'MoveTasker\signing'
$keyFile = Join-Path $signingDir 'release.p12'
$passFile = Join-Path $signingDir 'password.dpapi'

if ($Initialize -and !(Test-Path -LiteralPath $keyFile)) {
    [IO.Directory]::CreateDirectory($signingDir) | Out-Null
    if (!(Test-Path -LiteralPath $passFile)) {
        $bytes = New-Object byte[] 36
        $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        $secret = ConvertTo-SecureString ([Convert]::ToBase64String($bytes)) -AsPlainText -Force
        [IO.File]::WriteAllText($passFile, (ConvertFrom-SecureString $secret))
        [Array]::Clear($bytes, 0, $bytes.Length)
    }
}

if (!(Test-Path -LiteralPath $passFile)) {
    throw 'Missing signing password. Run ". .\tools\signing.ps1 -Initialize" or restore your existing key and password.'
}

$securePass = ConvertTo-SecureString ([IO.File]::ReadAllText($passFile))
$credential = New-Object System.Management.Automation.PSCredential('signer', $securePass)
$env:MOVETASKER_KEYSTORE_PASSWORD = $credential.GetNetworkCredential().Password
$env:MOVETASKER_KEY_PASSWORD = $env:MOVETASKER_KEYSTORE_PASSWORD
$env:MOVETASKER_KEYSTORE = $keyFile
$env:MOVETASKER_KEY_ALIAS = 'movetasker'

if ($Initialize -and !(Test-Path -LiteralPath $keyFile)) {
    $javaHome = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { 'C:\Program Files\Android\Android Studio\jbr' }
    $keyTool = Join-Path $javaHome 'bin\keytool.exe'
    & $keyTool -genkeypair -alias $env:MOVETASKER_KEY_ALIAS -keystore $keyFile -storetype PKCS12 -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=Move Tasker Personal Release' -storepass:env MOVETASKER_KEYSTORE_PASSWORD -keypass:env MOVETASKER_KEY_PASSWORD
    if ($LASTEXITCODE) { throw 'Release key generation failed.' }
}

if (!(Test-Path -LiteralPath $keyFile)) {
    throw 'Release keystore is missing.'
}

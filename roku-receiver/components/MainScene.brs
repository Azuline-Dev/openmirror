sub init()
    m.video = m.top.findNode("mirrorVideo")
    m.fastAudio = m.top.findNode("fastAudio")
    m.posterA = m.top.findNode("fastPosterA")
    m.posterB = m.top.findNode("fastPosterB")
    m.statusGroup = m.top.findNode("statusGroup")
    m.titleLabel = m.top.findNode("titleLabel")
    m.statusLabel = m.top.findNode("statusLabel")
    m.retryTimer = m.top.findNode("retryTimer")
    m.fastTimer = m.top.findNode("fastTimer")

    m.currentUrl = ""
    m.currentMode = ""
    m.retryCount = 0
    m.maxRetries = 5
    m.frameSeq = 0
    m.useA = true

    m.video.observeField("state", "onVideoStateChange")
    m.retryTimer.observeField("fire", "onRetryTimer")
    m.fastTimer.observeField("fire", "onFastTick")
    m.posterA.observeField("loadStatus", "onPosterALoad")
    m.posterB.observeField("loadStatus", "onPosterBLoad")
    m.top.setFocus(true)
end sub

sub onLaunchRequest()
    req = m.top.launchRequest
    if req = invalid or req.url = invalid or req.url = "" then return

    stopAllMedia()
    m.currentUrl = req.url
    m.currentMode = "hls"
    if req.mode <> invalid and req.mode <> "" then m.currentMode = req.mode
    m.retryCount = 0

    if m.currentMode = "fast"
        audioUrl = ""
        if req.audioUrl <> invalid then audioUrl = req.audioUrl
        startFastMode(m.currentUrl, audioUrl)
    else
        startHlsPlayback(m.currentUrl)
    end if
end sub

sub onStopStream()
    stopAllMedia()
    m.currentUrl = ""
    m.currentMode = ""
    m.statusGroup.visible = true
    m.titleLabel.text = "OpenMirror Ready"
    m.statusLabel.text = "Mirroring stopped. Ready when you are."
end sub

sub stopAllMedia()
    m.retryTimer.control = "stop"
    m.fastTimer.control = "stop"
    m.video.control = "stop"
    m.video.content = invalid
    m.video.visible = false
    m.fastAudio.control = "stop"
    m.fastAudio.content = invalid
    m.posterA.visible = false
    m.posterB.visible = false
    m.posterA.uri = ""
    m.posterB.uri = ""
end sub

sub startFastMode(url as String, audioUrl as String)
    m.titleLabel.text = "Fast Screen Mode..."
    m.statusLabel.text = url
    m.statusGroup.visible = true
    m.frameSeq = 0
    m.useA = true
    fetchNextFastFrame()
    if audioUrl <> ""
        ac = CreateObject("roSGNode", "ContentNode")
        ac.setFields({
            url: audioUrl,
            streamFormat: "wav",
            live: true
        })
        m.fastAudio.content = ac
        m.fastAudio.control = "play"
    end if
end sub

sub fetchNextFastFrame()
    if m.currentMode <> "fast" or m.currentUrl = "" then return
    m.frameSeq = m.frameSeq + 1
    frameUri = m.currentUrl + "?n=" + m.frameSeq.ToStr()
    if m.useA
        m.posterA.uri = frameUri
    else
        m.posterB.uri = frameUri
    end if
end sub

sub onPosterALoad()
    if m.currentMode <> "fast" then return
    st = m.posterA.loadStatus
    if st = "ready"
        m.posterA.visible = true
        m.posterB.visible = false
        m.statusGroup.visible = false
        m.useA = false
        fetchNextFastFrame()
    else if st = "failed"
        m.fastTimer.control = "start"
    end if
end sub

sub onPosterBLoad()
    if m.currentMode <> "fast" then return
    st = m.posterB.loadStatus
    if st = "ready"
        m.posterB.visible = true
        m.posterA.visible = false
        m.statusGroup.visible = false
        m.useA = true
        fetchNextFastFrame()
    else if st = "failed"
        m.fastTimer.control = "start"
    end if
end sub

sub onFastTick()
    fetchNextFastFrame()
end sub

sub startHlsPlayback(url as String)
    m.titleLabel.text = "Connecting..."
    m.statusLabel.text = url
    m.statusGroup.visible = true

    content = CreateObject("roSGNode", "ContentNode")
    content.setFields({
        url: url,
        streamFormat: "hls",
        live: true
    })

    m.video.content = content
    m.video.visible = true
    m.video.control = "play"
    m.video.setFocus(true)
end sub

sub onVideoStateChange()
    if m.currentMode <> "hls" then return
    state = m.video.state
    print "OpenMirror Video State: "; state

    if state = "playing"
        m.retryCount = 0
        m.statusGroup.visible = false
    else if state = "error"
        print "OpenMirror Video Error: "; m.video.errorCode; " "; m.video.errorMsg
        if m.currentUrl <> "" and m.retryCount < m.maxRetries
            m.retryCount = m.retryCount + 1
            m.video.visible = false
            m.statusGroup.visible = true
            m.titleLabel.text = "Reconnecting (" + m.retryCount.ToStr() + "/" + m.maxRetries.ToStr() + ")..."
            m.statusLabel.text = m.video.errorMsg
            m.retryTimer.control = "start"
        else
            m.video.visible = false
            m.statusGroup.visible = true
            m.titleLabel.text = "Stream Disconnected"
            m.statusLabel.text = "Tap Start Mirroring on your phone to reconnect."
        end if
    else if state = "finished"
        onStopStream()
    end if
end sub

sub onRetryTimer()
    if m.currentMode = "hls" and m.currentUrl <> ""
        startHlsPlayback(m.currentUrl)
    end if
end sub

function onKeyEvent(key as String, press as Boolean) as Boolean
    if press and key = "back"
        if m.currentUrl <> ""
            onStopStream()
            return true
        end if
    end if
    return false
end function

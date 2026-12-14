sub Main(args as Dynamic)
    screen = CreateObject("roSGScreen")
    m.port = CreateObject("roMessagePort")
    screen.setMessagePort(m.port)

    scene = screen.CreateScene("MainScene")
    screen.show()

    ' Handle initial deep-link args from ECP /launch/dev?streamUrl=...&mode=fast|hls&audioUrl=...
    if args <> invalid and args.streamUrl <> invalid and args.streamUrl <> ""
        mode = "hls"
        if args.mode <> invalid and args.mode <> "" then mode = args.mode
        audioUrl = ""
        if args.audioUrl <> invalid then audioUrl = args.audioUrl
        scene.launchRequest = { url: args.streamUrl, mode: mode, audioUrl: audioUrl }
    end if

    ' Listen for ECP /input events while channel is already running
    input = CreateObject("roInput")
    input.SetMessagePort(m.port)

    while true
        msg = wait(0, m.port)
        msgType = type(msg)
        if msgType = "roSGScreenEvent"
            if msg.isScreenClosed() then return
        else if msgType = "roInputEvent"
            info = msg.GetInfo()
            if info <> invalid
                if info.action = "stop"
                    scene.stopStream = true
                else if info.streamUrl <> invalid and info.streamUrl <> ""
                    mode = "hls"
                    if info.mode <> invalid and info.mode <> "" then mode = info.mode
                    audioUrl = ""
                    if info.audioUrl <> invalid then audioUrl = info.audioUrl
                    scene.launchRequest = { url: info.streamUrl, mode: mode, audioUrl: audioUrl }
                end if
            end if
        end if
    end while
end sub

"""Generate narrow Java stand-ins for the vendored WebRTC surface used by MAX calls."""
import os
import sys

sys.path.insert(0, os.path.dirname(__file__))
from make import write, ANDROID


write("org.webrtc", "VideoSink", """
public interface VideoSink { void onFrame(VideoFrame frame); }
""")

write("org.webrtc", "VideoFrame", """
public class VideoFrame { }
""")

write("org.webrtc", "RendererCommon", """
public final class RendererCommon {
    public enum ScalingType { SCALE_ASPECT_FIT, SCALE_ASPECT_FILL, SCALE_ASPECT_BALANCED }
    public interface RendererEvents {
        void onFirstFrameRendered();
        void onFrameResolutionChanged(int width, int height, int rotation);
    }
}
""")

write("org.webrtc", "EglBase", """
public class EglBase {
    public static final int[] CONFIG_PLAIN = new int[0];
    public interface Context { }
    private final Context context = new Context() {};
    public Context getEglBaseContext() { return context; }
    public static EglBase create() { return new EglBase(); }
    public static EglBase create(Context context, int[] config) { return new EglBase(); }
    public void release() { }
}
""")

write("org.webrtc", "MediaStreamTrack", """
public class MediaStreamTrack {
    public String id() { return ""; }
    public boolean setEnabled(boolean enabled) { return true; }
    public void dispose() { }
}
""")

write("org.webrtc", "AudioSource", """
public class AudioSource { public void dispose() { } }
""")

write("org.webrtc", "AudioTrack", """
public class AudioTrack extends MediaStreamTrack { }
""")

write("org.webrtc", "VideoSource", """
public class VideoSource {
    public static class CapturerObserver { }
    public CapturerObserver getCapturerObserver() { return new CapturerObserver(); }
    public void dispose() { }
}
""")

write("org.webrtc", "VideoTrack", """
public class VideoTrack extends MediaStreamTrack {
    public void addSink(VideoSink sink) { }
    public void removeSink(VideoSink sink) { }
}
""")

write("org.webrtc", "SurfaceViewRenderer", """
public class SurfaceViewRenderer extends android.view.View implements VideoSink {
    public SurfaceViewRenderer(android.content.Context context) { super(context); }
    public void init(EglBase.Context context, RendererCommon.RendererEvents events) { }
    public void setScalingType(RendererCommon.ScalingType type) { }
    public void setEnableHardwareScaler(boolean enabled) { }
    public void setMirror(boolean mirror) { }
    public void release() { }
    @Override public void onFrame(VideoFrame frame) { }
}
""")

write("org.webrtc", "CameraVideoCapturer", """
public interface CameraVideoCapturer extends VideoCapturer {
    interface CameraSwitchHandler {
        void onCameraSwitchDone(boolean isFrontCamera);
        void onCameraSwitchError(String errorDescription);
    }
    void switchCamera(CameraSwitchHandler handler);
}
""")

write("org.webrtc", "VideoCapturer", """
public interface VideoCapturer {
    void initialize(SurfaceTextureHelper helper, android.content.Context context, VideoSource.CapturerObserver observer);
    void startCapture(int width, int height, int fps);
    void stopCapture() throws InterruptedException;
    void dispose();
}
""")

write("org.webrtc", "Camera2Enumerator", """
public class Camera2Enumerator {
    public Camera2Enumerator(android.content.Context context) { }
    public String[] getDeviceNames() { return new String[0]; }
    public boolean isFrontFacing(String name) { return false; }
    public boolean isBackFacing(String name) { return false; }
    public CameraVideoCapturer createCapturer(String name, Object events) { return null; }
}
""")

write("org.webrtc", "SurfaceTextureHelper", """
public class SurfaceTextureHelper {
    public static SurfaceTextureHelper create(String name, EglBase.Context context, boolean align) { return new SurfaceTextureHelper(); }
    public void dispose() { }
}
""")

write("org.webrtc", "DefaultVideoEncoderFactory", """
public class DefaultVideoEncoderFactory {
    public DefaultVideoEncoderFactory(EglBase.Context context, boolean enableIntelVp8, boolean enableH264HighProfile) { }
}
""")

write("org.webrtc", "DefaultVideoDecoderFactory", """
public class DefaultVideoDecoderFactory {
    public DefaultVideoDecoderFactory(EglBase.Context context) { }
}
""")

write("org.webrtc", "IceCandidate", """
public class IceCandidate {
    public final String sdpMid;
    public final int sdpMLineIndex;
    public final String sdp;
    public IceCandidate(String mid, int line, String candidate) { sdpMid = mid; sdpMLineIndex = line; sdp = candidate; }
}
""")

write("org.webrtc", "MediaConstraints", """
public class MediaConstraints {
    public static class KeyValuePair {
        public KeyValuePair(String key, String value) { }
    }
    public final java.util.List<KeyValuePair> mandatory = new java.util.ArrayList<>();
}
""")

write("org.webrtc", "SessionDescription", """
public class SessionDescription {
    public enum Type {
        OFFER, ANSWER;
        public String canonicalForm() { return name().toLowerCase(java.util.Locale.US); }
    }
    public final Type type;
    public final String description;
    public SessionDescription(Type type, String description) { this.type = type; this.description = description; }
}
""")

write("org.webrtc", "SdpObserver", """
public interface SdpObserver {
    void onCreateSuccess(SessionDescription description);
    void onSetSuccess();
    void onCreateFailure(String error);
    void onSetFailure(String error);
}
""")

write("org.webrtc", "MediaStream", """
public class MediaStream { }
""")

write("org.webrtc", "RtpReceiver", """
public class RtpReceiver { public MediaStreamTrack track() { return null; } }
""")

write("org.webrtc", "RtpTransceiver", """
public class RtpTransceiver {
    public String getMid() { return null; }
    public RtpReceiver getReceiver() { return new RtpReceiver(); }
}
""")

write("org.webrtc", "DataChannel", """
public class DataChannel {
    public static class Init { public boolean ordered; }
    public static class Buffer {
        public Buffer(java.nio.ByteBuffer data, boolean binary) { }
    }
    public enum State { CONNECTING, OPEN, CLOSING, CLOSED }
    public State state() { return State.CLOSED; }
    public boolean send(Buffer buffer) { return false; }
    public String label() { return ""; }
    public void close() { }
    public void dispose() { }
}
""")

write("org.webrtc", "PeerConnection", """
public class PeerConnection {
    public enum IceConnectionState { NEW, CHECKING, CONNECTED, COMPLETED, FAILED, DISCONNECTED, CLOSED }
    public enum IceGatheringState { NEW, GATHERING, COMPLETE }
    public enum SignalingState { STABLE, HAVE_LOCAL_OFFER, HAVE_REMOTE_OFFER, CLOSED }
    public enum SdpSemantics { PLAN_B, UNIFIED_PLAN }
    public enum ContinualGatheringPolicy { GATHER_ONCE, GATHER_CONTINUALLY }
    public static class IceServer {
        public static Builder builder(String url) { return new Builder(); }
        public static class Builder {
            public Builder setUsername(String value) { return this; }
            public Builder setPassword(String value) { return this; }
            public IceServer createIceServer() { return new IceServer(); }
        }
    }
    public static class RTCConfiguration {
        public SdpSemantics sdpSemantics;
        public ContinualGatheringPolicy continualGatheringPolicy;
        public RTCConfiguration(java.util.List<IceServer> servers) { }
    }
    public interface Observer {
        void onSignalingChange(SignalingState state);
        void onIceConnectionChange(IceConnectionState state);
        void onIceConnectionReceivingChange(boolean receiving);
        void onIceGatheringChange(IceGatheringState state);
        void onIceCandidate(IceCandidate candidate);
        void onIceCandidatesRemoved(IceCandidate[] candidates);
        void onAddStream(MediaStream stream);
        void onRemoveStream(MediaStream stream);
        void onDataChannel(DataChannel channel);
        void onRenegotiationNeeded();
        void onAddTrack(RtpReceiver receiver, MediaStream[] streams);
        void onTrack(RtpTransceiver transceiver);
        void onRemoveTrack(RtpReceiver receiver);
    }
    public SessionDescription getLocalDescription() { return null; }
    public void createOffer(SdpObserver observer, MediaConstraints constraints) { }
    public void createAnswer(SdpObserver observer, MediaConstraints constraints) { }
    public void setLocalDescription(SdpObserver observer, SessionDescription description) { }
    public void setRemoteDescription(SdpObserver observer, SessionDescription description) { }
    public boolean addIceCandidate(IceCandidate candidate) { return true; }
    public void restartIce() { }
    public SignalingState signalingState() { return SignalingState.STABLE; }
    public DataChannel createDataChannel(String label, DataChannel.Init init) { return null; }
    public Object addTrack(MediaStreamTrack track, java.util.List<String> streamIds) { return null; }
    public void close() { }
    public void dispose() { }
}
""")

write("org.webrtc", "PeerConnectionFactory", """
public class PeerConnectionFactory {
    public static class InitializationOptions {
        public static Builder builder(android.content.Context context) { return new Builder(); }
        public static class Builder {
            public Builder setNativeLibraryLoader(NativeLibraryLoader loader) { return this; }
            public InitializationOptions createInitializationOptions() { return new InitializationOptions(); }
        }
    }
    public static class Builder {
        public Builder setAudioDeviceModule(org.webrtc.audio.AudioDeviceModule module) { return this; }
        public Builder setVideoEncoderFactory(DefaultVideoEncoderFactory factory) { return this; }
        public Builder setVideoDecoderFactory(DefaultVideoDecoderFactory factory) { return this; }
        public PeerConnectionFactory createPeerConnectionFactory() { return new PeerConnectionFactory(); }
    }
    public static void initialize(InitializationOptions options) { }
    public static Builder builder() { return new Builder(); }
    public PeerConnection createPeerConnection(PeerConnection.RTCConfiguration config, PeerConnection.Observer observer) { return new PeerConnection(); }
    public AudioSource createAudioSource(MediaConstraints constraints) { return new AudioSource(); }
    public AudioTrack createAudioTrack(String id, AudioSource source) { return new AudioTrack(); }
    public VideoSource createVideoSource(boolean screencast) { return new VideoSource(); }
    public VideoTrack createVideoTrack(String id, VideoSource source) { return new VideoTrack(); }
}
""")
write("org.webrtc", "NativeLibraryLoader",
      "public interface NativeLibraryLoader { boolean load(String name); }")

write("org.webrtc.audio", "AudioDeviceModule", """
public class AudioDeviceModule { }
""")

write("org.webrtc.audio", "JavaAudioDeviceModule", """
public class JavaAudioDeviceModule {
    public static Builder builder(android.content.Context context) { return new Builder(); }
    public static class Builder {
        public AudioDeviceModule createAudioDeviceModule() { return new AudioDeviceModule(); }
    }
}
""")

write("org.webrtc", "ScreenCapturerAndroid", """
public class ScreenCapturerAndroid implements VideoCapturer {
    public ScreenCapturerAndroid(android.content.Intent result, android.media.projection.MediaProjection.Callback callback) { }
    @Override public void initialize(SurfaceTextureHelper helper, android.content.Context context, VideoSource.CapturerObserver observer) { }
    @Override public void startCapture(int width, int height, int fps) { }
    @Override public void stopCapture() { }
    @Override public void dispose() { }
}
""", ANDROID)

print("WebRTC compile-check stubs generated")

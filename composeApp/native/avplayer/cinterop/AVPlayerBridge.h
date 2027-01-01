#import <AVFoundation/AVFoundation.h>
#import <CoreMedia/CoreMedia.h>
#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>

typedef void (^AudioSegmentCallback)(const float *pcmData, int numFrames, int numChannels, int sampleRate);
typedef void (^PreviewFrameCallback)(UIImage * _Nullable image, NSError * _Nullable error);

/**
 * Thin Objective-C bridge over AVPlayer and AVPlayerLayer.
 *
 * Rationale: against the Xcode 26.5 SDK, Kotlin/Native's cinterop fails to
 * merge AVPlayer's and AVPlayerLayer's Objective-C category / property methods
 * (play/pause/rate/seekToTime/addPeriodicTimeObserver..., setPlayer:, etc.)
 * into the generated Kotlin classes, so those calls are unresolvable from
 * Kotlin. This wrapper re-exposes the calls needed by the player composable as
 * instance methods on a plain NSObject subclass, whose methods cinterop merges
 * correctly. It is a toolchain workaround, not application logic — keep it
 * minimal.
 */
@interface AVPlayerBridge : NSObject

@property (nonatomic, strong, readonly) AVPlayer *player;
@property (nonatomic, strong, readonly) AVPlayerLayer *playerLayer;

// Configures the shared AVAudioSession for `.playback` (background audio).
// Returns NO on failure. Lives here for the same category-merge reason as the
// rest of this class: AVAudioSession's setCategory/setActive are declared in
// AVFAudio categories that cinterop fails to merge onto the generated class.
+ (BOOL)configurePlaybackSession;

// Decodes one frame from any stream AVPlayer can play, including ordinary HLS
// playlists (which AVAssetImageGenerator cannot thumbnail unless they expose an
// I-frame-only rendition). The callback always runs on the main queue, once.
//
// The error is NSURLErrorTimedOut when no frame came within [timeout] seconds, which
// on a slow link says nothing about the stream, and anything else when the stream
// can't be played. A scrub preview is worthless a few seconds late; a gallery
// thumbnail is worth waiting for (#185).
//
// Run the returned block, from any thread, once nobody wants the frame any more:
// the capture downloads from the same link as the player. Running it after the
// callback does nothing.
+ (dispatch_block_t)capturePreviewFrameForURL:(NSURL *)url
                                       atTime:(CMTime)time
                                      timeout:(NSTimeInterval)timeout
                                   completion:(PreviewFrameCallback)completion;

// Tells how long the media in a downloaded package is, in seconds: NaN if it can't be read.
// The completion always runs on the main queue, once.
+ (void)loadDurationOfFile:(NSURL *)file completion:(void (^)(NSTimeInterval seconds))completion;

// Decodes one HLS "packed audio" segment — an ID3 header followed by raw ADTS
// AAC frames, which is what the `_aac` rendition serves — into mono float PCM.
//
// This exists because live captions cannot read the player's audio directly:
// MTAudioProcessingTap is not supported for HTTP Live Streaming, so an audio tap
// on the playing item is created and installed successfully but its process
// callback is never invoked. The caption pipeline instead fetches the audio-only
// rendition's segments over plain HTTP and decodes them here.
//
// Returns NO if the segment could not be decoded. [callback] is invoked
// synchronously, once, before returning; the pointer it receives is only valid
// for the duration of the call.
+ (BOOL)decodeAudioSegment:(NSData *)data callback:(AudioSegmentCallback)callback;

// A player with no item yet: the screen loads one once it knows whether the
// stream has a quality ladder (see -loadMultivariantPlaylist:).
- (instancetype)init;
- (instancetype)initWithURL:(NSURL *)url;

// Plays [url] as is.
- (void)loadURL:(NSURL *)url;

// Plays a multivariant playlist held in memory, so AVPlayer's own ABR can switch
// between renditions the server never advertises together. AVPlayer takes no
// data: or blob: URLs, so the playlist is served under a private URL scheme by an
// AVAssetResourceLoader delegate. Its variant URIs must be absolute https URLs:
// AVPlayer then fetches every media playlist and segment itself, and only this
// one text file goes through the delegate. An AirPlay receiver can't fetch the
// private scheme; the app shows no AirPlay button, but Control Center can still
// route to one, and that case is untested.
- (void)loadMultivariantPlaylist:(NSString *)playlist;

// Transport
// AVPlayer gives up on an item after long enough without a connection, and neither
// its own play nor a seek gets that item going again. Play then loads the stream
// afresh and carries on from the same position.
- (void)play;
- (void)pause;
// YES once AVPlayer has given up on the item (see -play). It has paused itself by
// then, so the rate reads zero.
- (BOOL)hasGivenUp;
// Loads the stream afresh and plays on from the same position, whatever state the
// item is in. If the viewer has moved and AVPlayer hasn't got there yet, that is where
// they moved to, here and in every other reload. With a ladder, the player plays that from now on, as it does after
// -loadMultivariantPlaylist:. Without one it loads what it had.
- (void)reloadWithLadder:(nullable NSString *)playlist;
// Asked at every reload: YES for the live edge, NO for the position it was at, which is
// also what happens while this is unset. Where the methods here say "the same position",
// a live viewer gets the live edge. Called with the current position and -liveEdge, in
// seconds, and whether the viewer has paused.
@property (nonatomic, copy, nullable) BOOL (^reloadsAtLiveEdge)(double position, double liveEdge, BOOL paused);
// The end of the seekable range in seconds, or NaN unless the item has loaded and is
// live. It stands still while the connection is down.
- (double)liveEdge;
// YES once the current item is ready to play. Until then its duration is indefinite
// whether the stream is live or recorded, so it says nothing about which (#212).
- (BOOL)isReadyToPlay;
// YES while the current item's duration is indefinite. That is a live stream only once
// -isReadyToPlay; before that a recording reads the same.
- (BOOL)hasIndefiniteDuration;
// Call this regularly. A reload for the live edge finds nothing live if the event ended
// meanwhile, and would play the recording from its start: this returns it to the old
// position.
- (void)settleReload;
// While the app can't be seen, plays [url] (the `_aac` rendition's chunklist, as a
// media playlist of its own) in place of what is loaded, from the same position, so
// nothing but the sound is downloaded. AVPlayer won't pick the ladder's audio-only
// tier just because nobody watches. Play and pause carry over, and -play and
// -reloadWithLadder: reload this item while it lasts.
- (void)enterAudioOnly:(NSURL *)url;
// Loads what played before -enterAudioOnly: again, from the current position: the
// ladder [playlist] if given (freshly resolved, for fresh chunklist tokens), else the
// one it had. Does nothing unless audio only.
- (void)leaveAudioOnlyWithLadder:(nullable NSString *)playlist;
- (BOOL)isAudioOnly;
// Changes whenever the item takes in data, so a stall in which it stands still is one
// that gets nothing. Not a unit of anything.
- (double)loadProgress;
// Bytes the current item has downloaded so far, from its access log. Starts again
// from zero with each new item.
- (double)bytesTransferred;
// How many seconds those downloads took, without the time between them.
- (double)transferSeconds;
- (float)rate;
// YES while the player should be playing but has no data to play, so it is frozen.
// The rate can't tell: it keeps the requested speed through a stall.
- (BOOL)isWaitingToPlay;
- (void)setMuted:(BOOL)muted;

// Stalls. -rate stays above zero while AVPlayer waits for data, so these read
// its time control status instead.
// YES while the picture and sound actually move.
- (BOOL)isPlaybackActive;
// YES while AVPlayer has an item, has been asked to play, and waits for data.
- (BOOL)isStalled;
// Seconds of media loaded past the playhead, in the loaded range that holds it.
- (double)secondsBufferedAhead;
// Plays from whatever is buffered now, instead of waiting until AVPlayer
// predicts it can play on without stalling.
- (void)playImmediately;

// Time / seeking (CMTime values)
- (CMTime)duration;
- (CMTime)currentTime;
- (void)seekToTime:(CMTime)time;
// YES from -seekToTime: until AVPlayer has finished that seek (or the newest of
// several). Meanwhile -currentTime and the time observer can still report the
// position from before it, which a slider must not follow. Without a connection that
// lasts until the stream is loaded again, which goes to the seek's target. Once
// playback runs it gives up after 15 s, in case AVPlayer never calls back.
- (BOOL)isSeeking;

// Periodic time observation (pass nil for queue to use the main queue).
- (id)addPeriodicTimeObserverForInterval:(CMTime)interval
                                   queue:(dispatch_queue_t)queue
                              usingBlock:(void (^)(CMTime time))block;
- (void)removeTimeObserver:(id)observer;

// Item lifecycle
- (void)replaceCurrentItemWithItem:(AVPlayerItem *)item;

// Creates a clipping UIView hosting this bridge's playerLayer.
// It automatically resizes the player layer to match its bounds and zoom, and
// caps the item's preferredMaximumResolution by the pixels the layer covers (see
// +resolutionCapForPixels:ladder:), so ABR fetches nothing larger than the picture needs.
- (UIView *)createPlayerView;
// The size of the smallest tier in [ladder], a multivariant playlist, that fills a picture
// drawn over [pixels], or [pixels] if none does or there is no ladder. The same rule as
// Android's ViewportTrackSelection. Capped at the pixels themselves, an iPhone held upright
// got 360p on any link: it draws the picture 678 lines high, and 720p doesn't fit in that.
+ (CGSize)resolutionCapForPixels:(CGSize)pixels ladder:(nullable NSString *)ladder;
// The height of that tier for the picture on screen, if the tier is larger than the picture
// is drawn, or else 0. Only then does staysWithinPicture make a difference.
- (double)heightOfLargerTier;
// YES for no tier larger than the picture is drawn, for a link that has no room for one.
@property (nonatomic, assign) BOOL staysWithinPicture;

// Offsets are fractions of the viewport, independent of Compose pixels / UIKit points.
- (void)setVideoZoomScale:(float)scale offsetX:(float)offsetX offsetY:(float)offsetY;

// Quality / Rendition controls
@property (nonatomic, assign) double preferredPeakBitRate;
- (void)setVideoEnabled:(BOOL)enabled;

// Metrics
- (CGSize)videoSize;
- (CMTime)bufferedDuration;
// Video frames drawn per second right now; 0 while only sound plays. The video
// track itself is no sign of a picture: AVPlayer keeps it to hold the last frame.
- (float)videoFrameRate;
// The declared BANDWIDTH of the variant last switched to, or 0 or less while it is
// unknown. It follows the download, which runs ahead of the picture on screen.
- (double)indicatedBitRate;

@end

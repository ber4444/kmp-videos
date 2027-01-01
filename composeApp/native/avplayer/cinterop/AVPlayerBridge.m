#import "AVPlayerBridge.h"
#import <AVFAudio/AVFAudio.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreImage/CoreImage.h>
#import <CoreVideo/CoreVideo.h>

// Length of an ID3v2 tag at the head of [data], or 0 if there is none. HLS
// packed-audio segments carry one (it holds the PTS as a PRIV frame); the ADTS
// parser wants the raw frames, so it has to come off first.
static NSUInteger ICSID3TagLength(NSData *data) {
    if (data.length < 10) return 0;
    const uint8_t *bytes = (const uint8_t *)data.bytes;
    if (memcmp(bytes, "ID3", 3) != 0) return 0;
    // Bytes 6..9 are a "syncsafe" integer: 7 significant bits each.
    NSUInteger size = ((NSUInteger)(bytes[6] & 0x7F) << 21)
                    | ((NSUInteger)(bytes[7] & 0x7F) << 14)
                    | ((NSUInteger)(bytes[8] & 0x7F) << 7)
                    | ((NSUInteger)(bytes[9] & 0x7F));
    NSUInteger total = 10 + size;
    return total <= data.length ? total : 0;
}

// The private scheme -loadMultivariantPlaylist: serves its playlist under. Only
// the multivariant playlist itself uses it; every URI inside is absolute https.
static NSString *const ICSLadderScheme = @"apollo-ladder";

// Answers AVFoundation's request for the one in-memory playlist and declines
// everything else, which AVFoundation then loads over the network itself.
@interface ICSLadderPlaylistLoader : NSObject <AVAssetResourceLoaderDelegate>
- (instancetype)initWithPlaylist:(NSData *)playlist;
@end

@implementation ICSLadderPlaylistLoader {
    NSData *_playlist;
}

- (instancetype)initWithPlaylist:(NSData *)playlist {
    self = [super init];
    if (self) {
        _playlist = [playlist copy];
    }
    return self;
}

- (BOOL)resourceLoader:(AVAssetResourceLoader *)resourceLoader
    shouldWaitForLoadingOfRequestedResource:(AVAssetResourceLoadingRequest *)loadingRequest {
    if (![loadingRequest.request.URL.scheme isEqualToString:ICSLadderScheme]) return NO;

    AVAssetResourceLoadingDataRequest *dataRequest = loadingRequest.dataRequest;
    if (dataRequest != nil) {
        long long length = (long long)_playlist.length;
        long long offset = MIN(MAX(dataRequest.currentOffset, 0), length);
        long long wanted = dataRequest.requestsAllDataToEndOfResource
            ? length - offset
            : MIN((long long)dataRequest.requestedLength, length - offset);
        [dataRequest respondWithData:[_playlist subdataWithRange:NSMakeRange((NSUInteger)offset, (NSUInteger)wanted)]];
    }
    [loadingRequest finishLoading];
    return YES;
}

@end

// One preview frame, from its own short-lived player. Everything runs on the main
// queue, and ends in -finishWithImage:error: exactly once.
@interface ICSPreviewFrameCapture : NSObject
- (instancetype)initWithCompletion:(PreviewFrameCallback)completion;
- (void)startWithURL:(NSURL *)url atTime:(CMTime)time timeout:(NSTimeInterval)timeout;
- (void)cancel;
@end

@implementation ICSPreviewFrameCapture {
    // Nil once the capture has finished, which is how the pending timers know.
    PreviewFrameCallback _completion;
    AVPlayer *_player;
    AVPlayerItemVideoOutput *_output;
    BOOL _didSeek;
    NSUInteger _attempts;
    // Polls allowed after the seek: all but the first second of the timeout.
    NSUInteger _maxAttempts;
}

- (instancetype)initWithCompletion:(PreviewFrameCallback)completion {
    self = [super init];
    if (self) {
        _completion = [completion copy];
    }
    return self;
}

- (void)startWithURL:(NSURL *)url atTime:(CMTime)time timeout:(NSTimeInterval)timeout {
    if (_completion == nil) return;
    // 40 polls of 50 ms for a 3 s timeout, as before the timeout was a parameter.
    _maxAttempts = (NSUInteger)MAX(1.0, (timeout - 1.0) / 0.05);

    _output = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:@{
        (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_32BGRA),
    }];
    AVPlayerItem *item = [AVPlayerItem playerItemWithURL:url];
    [item addOutput:_output];
    _player = [AVPlayer playerWithPlayerItem:item];

    [_player seekToTime:time
        toleranceBefore:kCMTimeZero
         toleranceAfter:kCMTimeZero
      completionHandler:^(BOOL finished) {
        dispatch_async(dispatch_get_main_queue(), ^{
            [self didSeek:finished];
        });
    }];
    [self poll];

    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(timeout * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [self finishWithImage:nil error:[self errorWithCode:NSURLErrorTimedOut description:@"Timed out preparing the video preview."]];
    });
}

- (void)didSeek:(BOOL)finished {
    if (_completion == nil) return;
    if (!finished) {
        [self finishWithImage:nil error:[self errorWithCode:NSURLErrorUnknown description:@"AVPlayer could not seek to the preview position."]];
        return;
    }
    _didSeek = YES;
    [_player play];
}

- (void)poll {
    if (_completion == nil) return;

    AVPlayerItem *item = _player.currentItem;
    // A rendition the server doesn't have fails here. Waiting it out would make it
    // look like a slow link, and the caller treats those two differently.
    if (item.status == AVPlayerItemStatusFailed) {
        [self finishWithImage:nil error:item.error ?: [self errorWithCode:NSURLErrorUnknown description:@"AVPlayer could not play the stream."]];
        return;
    }
    if (_didSeek) {
        UIImage *image = [self newestFrameOfItem:item];
        if (image != nil) {
            [self finishWithImage:image error:nil];
            return;
        }
        _attempts += 1;
        if (_attempts >= _maxAttempts) {
            [self finishWithImage:nil error:[self errorWithCode:NSURLErrorTimedOut description:@"Timed out waiting for a decoded video frame."]];
            return;
        }
    }
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.05 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [self poll];
    });
}

- (UIImage *)newestFrameOfItem:(AVPlayerItem *)item {
    CMTime itemTime = item.currentTime;
    if (![_output hasNewPixelBufferForItemTime:itemTime]) return nil;
    CVPixelBufferRef pixelBuffer = [_output copyPixelBufferForItemTime:itemTime itemTimeForDisplay:nil];
    if (pixelBuffer == NULL) return nil;
    CIImage *ciImage = [CIImage imageWithCVPixelBuffer:pixelBuffer];
    CGImageRef cgImage = [[CIContext contextWithOptions:nil] createCGImage:ciImage fromRect:ciImage.extent];
    CVPixelBufferRelease(pixelBuffer);
    if (cgImage == NULL) return nil;
    UIImage *image = [UIImage imageWithCGImage:cgImage];
    CGImageRelease(cgImage);
    return image;
}

- (void)cancel {
    [self finishWithImage:nil error:[self errorWithCode:NSURLErrorCancelled description:@"The preview is no longer needed."]];
}

- (void)finishWithImage:(UIImage *)image error:(NSError *)error {
    PreviewFrameCallback completion = _completion;
    if (completion == nil) return;
    _completion = nil;
    // Pausing isn't enough: a paused player goes on filling its buffer, and the
    // timers above keep this one alive until the timeout. On a 500 kbps link that took
    // the bandwidth a concert needed to start with a picture (#176).
    [_player pause];
    [_player replaceCurrentItemWithPlayerItem:nil];
    _player = nil;
    _output = nil;
    completion(image, error);
}

- (NSError *)errorWithCode:(NSInteger)code description:(NSString *)description {
    return [NSError errorWithDomain:NSURLErrorDomain code:code userInfo:@{NSLocalizedDescriptionKey: description}];
}

@end

@interface AVPlayerBridgeView : UIView
@property (nonatomic, strong) AVPlayerLayer *playerLayer;
@property (nonatomic, assign) CGFloat zoomScale;
@property (nonatomic, assign) CGPoint zoomOffset;
// The pixels the player layer covers on screen, zoom included; zero until the
// view is laid out in a window.
@property (nonatomic, assign) CGSize drawnPixels;
// Called after drawnPixels has changed.
@property (nonatomic, copy) void (^drawnPixelsChanged)(void);
@end

@implementation AVPlayerBridgeView
- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat width = self.bounds.size.width;
    CGFloat height = self.bounds.size.height;
    // The outer view clips the picture without scaling the Compose overlays.
    // Disable implicit layer animation so the picture tracks the fingers directly.
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    self.playerLayer.frame = CGRectMake(
        width * (1 - self.zoomScale) / 2 + self.zoomOffset.x * width,
        height * (1 - self.zoomScale) / 2 + self.zoomOffset.y * height,
        width * self.zoomScale,
        height * self.zoomScale
    );
    [CATransaction commit];

    // The bridge caps ABR by the pixels the picture is drawn at. AVPlayer has a
    // display-size cap of its own, but before layout it measures the layer in points,
    // which starts a 3x screen on the 160p tier; a cap set on the item replaces that guess.
    if (self.window == nil) return;
    CGFloat scale = self.traitCollection.displayScale;
    CGSize size = self.playerLayer.frame.size;
    if (scale <= 0 || size.width <= 0 || size.height <= 0) return;
    CGSize pixels = CGSizeMake(ceil(size.width * scale), ceil(size.height * scale));
    if (CGSizeEqualToSize(pixels, self.drawnPixels)) return;
    self.drawnPixels = pixels;
    if (self.drawnPixelsChanged) self.drawnPixelsChanged();
}
@end

@interface AVPlayerBridge ()
@property (nonatomic, weak) AVPlayerBridgeView *playerView;
// AVAssetResourceLoader holds its delegate weakly, so the bridge keeps the
// loader alive for as long as its item plays.
@property (nonatomic, strong) ICSLadderPlaylistLoader *ladderLoader;
@property (nonatomic, strong) dispatch_queue_t ladderLoaderQueue;
// What is loaded, kept so that play can load it again: one or the other is set.
@property (nonatomic, strong) NSURL *sourceURL;
@property (nonatomic, copy) NSString *sourcePlaylist;
// Set while the app is in the background: this plays instead, and the two above say
// what to go back to.
@property (nonatomic, strong) NSURL *audioOnlyURL;
// Where playback was before a reload for the live edge, until the new item has loaded
// and says whether the stream is still live. Invalid otherwise.
@property (nonatomic, assign) CMTime positionBeforeLiveReload;
// Set from whichever thread posts the notification.
@property (atomic, assign) BOOL itemGaveUp;
// Seeks started by -seekToTime: that AVPlayer hasn't finished. Main queue only.
@property (nonatomic, assign) NSInteger pendingSeeks;
@property (nonatomic, assign) CFAbsoluteTime lastSeekStart;
// Where the newest seek is going, until it gets there; invalid otherwise. A seek made
// without a connection isn't in the player's current time, so a reload that went by that
// alone took the viewer back to the spot they had left (#207).
@property (nonatomic, assign) CMTime seekTarget;
@property (nonatomic, assign) NSUInteger newestSeek;
@end

@implementation AVPlayerBridge

+ (BOOL)configurePlaybackSession {
    AVAudioSession *session = [AVAudioSession sharedInstance];
    NSError *error = nil;
    [session setCategory:AVAudioSessionCategoryPlayback
                    mode:AVAudioSessionModeDefault
                 options:0
                   error:&error];
    if (error != nil) {
        return NO;
    }
    [session setActive:YES error:&error];
    return error == nil;
}

+ (dispatch_block_t)capturePreviewFrameForURL:(NSURL *)url
                                       atTime:(CMTime)time
                                      timeout:(NSTimeInterval)timeout
                                   completion:(PreviewFrameCallback)completion {
    ICSPreviewFrameCapture *capture = [[ICSPreviewFrameCapture alloc] initWithCompletion:completion];
    dispatch_async(dispatch_get_main_queue(), ^{
        [capture startWithURL:url atTime:time timeout:timeout];
    });
    return ^{
        dispatch_async(dispatch_get_main_queue(), ^{
            [capture cancel];
        });
    };
}

+ (void)loadDurationOfFile:(NSURL *)file completion:(void (^)(NSTimeInterval seconds))completion {
    AVURLAsset *asset = [AVURLAsset URLAssetWithURL:file options:nil];
    [asset loadValuesAsynchronouslyForKeys:@[ @"duration" ] completionHandler:^{
        BOOL loaded = [asset statusOfValueForKey:@"duration" error:nil] == AVKeyValueStatusLoaded;
        NSTimeInterval seconds = loaded ? CMTimeGetSeconds(asset.duration) : NAN;
        dispatch_async(dispatch_get_main_queue(), ^{ completion(seconds); });
    }];
}

+ (BOOL)decodeAudioSegment:(NSData *)data callback:(AudioSegmentCallback)callback {
    if (data.length == 0 || callback == nil) return NO;

    NSUInteger offset = ICSID3TagLength(data);
    if (offset >= data.length) return NO;
    NSData *adts = offset > 0 ? [data subdataWithRange:NSMakeRange(offset, data.length - offset)]
                              : data;

    // AVAudioFile reads from a URL, not memory, so the frames go to a temp file.
    // The extension matters: it is how AudioFile picks the ADTS parser.
    NSString *name = [NSString stringWithFormat:@"ics-caption-%@.aac", [[NSUUID UUID] UUIDString]];
    NSURL *tmp = [NSURL fileURLWithPath:[NSTemporaryDirectory() stringByAppendingPathComponent:name]];
    if (![adts writeToURL:tmp atomically:YES]) return NO;

    BOOL ok = NO;
    @try {
        NSError *error = nil;
        AVAudioFile *file = [[AVAudioFile alloc] initForReading:tmp error:&error];
        if (file == nil || error != nil) return NO;

        AVAudioFormat *format = file.processingFormat;
        AVAudioFrameCount frames = (AVAudioFrameCount)file.length;
        if (frames == 0 || format.channelCount == 0) return NO;

        AVAudioPCMBuffer *buffer = [[AVAudioPCMBuffer alloc] initWithPCMFormat:format
                                                                 frameCapacity:frames];
        if (buffer == nil || ![file readIntoBuffer:buffer error:&error] || error != nil) return NO;

        AVAudioFrameCount decoded = buffer.frameLength;
        if (decoded == 0 || buffer.floatChannelData == NULL) return NO;

        // processingFormat is always deinterleaved float32, so downmix here and
        // hand back a single channel — the Kotlin side then treats it exactly
        // like any other mono PCM source.
        AVAudioChannelCount channels = format.channelCount;
        float *mono = (float *)malloc(sizeof(float) * decoded);
        if (mono == NULL) return NO;
        for (AVAudioFrameCount i = 0; i < decoded; i++) {
            float sum = 0.0f;
            for (AVAudioChannelCount c = 0; c < channels; c++) {
                sum += buffer.floatChannelData[c][i];
            }
            mono[i] = sum / (float)channels;
        }

        callback(mono, (int)decoded, 1, (int)format.sampleRate);
        free(mono);
        ok = YES;
    } @finally {
        [[NSFileManager defaultManager] removeItemAtURL:tmp error:nil];
    }
    return ok;
}

- (instancetype)init {
    self = [super init];
    if (self) {
        _player = [[AVPlayer alloc] init];
        // Left to the system, the sound stops as the app goes to the background on iOS 27:
        // it pauses a player with video after a second, and nothing starts it again. iOS 26
        // let it play on. That pause would come before the swap to the audio-only rendition.
        _player.audiovisualBackgroundPlaybackPolicy = AVPlayerAudiovisualBackgroundPlaybackPolicyContinuesIfPossible;
        _playerLayer = [AVPlayerLayer playerLayerWithPlayer:_player];
        _playerLayer.videoGravity = AVLayerVideoGravityResizeAspect;
        _positionBeforeLiveReload = kCMTimeInvalid;
        _seekTarget = kCMTimeInvalid;
        _ladderLoaderQueue = dispatch_queue_create("apollo.ladder-playlist", DISPATCH_QUEUE_SERIAL);
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(itemFailedToPlayToEnd:)
                                                     name:AVPlayerItemFailedToPlayToEndTimeNotification
                                                   object:nil];
    }
    return self;
}

- (instancetype)initWithURL:(NSURL *)url {
    self = [self init];
    if (self) {
        [self loadURL:url];
    }
    return self;
}

- (void)loadURL:(NSURL *)url {
    self.sourceURL = url;
    self.sourcePlaylist = nil;
    self.ladderLoader = nil;
    [self installItem:[AVPlayerItem playerItemWithURL:url]];
}

- (void)loadMultivariantPlaylist:(NSString *)playlist {
    self.sourcePlaylist = playlist;
    self.sourceURL = nil;
    NSData *data = [playlist dataUsingEncoding:NSUTF8StringEncoding];
    ICSLadderPlaylistLoader *loader = [[ICSLadderPlaylistLoader alloc] initWithPlaylist:data];
    NSURLComponents *components = [[NSURLComponents alloc] init];
    components.scheme = ICSLadderScheme;
    components.host = @"ladder";
    components.path = @"/playlist.m3u8";
    AVURLAsset *asset = [AVURLAsset URLAssetWithURL:components.URL options:nil];
    [asset.resourceLoader setDelegate:loader queue:self.ladderLoaderQueue];
    self.ladderLoader = loader;
    [self installItem:[AVPlayerItem playerItemWithAsset:asset]];
}

- (void)installItem:(AVPlayerItem *)item {
    // A view laid out before the item arrives has already measured the picture.
    [self capResolutionOfItem:item];
    self.itemGaveUp = NO;
    [self.player replaceCurrentItemWithPlayerItem:item];
}

- (void)capResolutionOfItem:(AVPlayerItem *)item {
    CGSize pixels = self.playerView.drawnPixels;
    CGSize cap = self.staysWithinPicture ? pixels : [AVPlayerBridge resolutionCapForPixels:pixels ladder:self.sourcePlaylist];
    if (!CGSizeEqualToSize(cap, item.preferredMaximumResolution)) item.preferredMaximumResolution = cap;
}

- (void)setStaysWithinPicture:(BOOL)stays {
    if (stays == _staysWithinPicture) return;
    _staysWithinPicture = stays;
    [self capResolutionOfItem:self.player.currentItem];
}

- (double)heightOfLargerTier {
    CGSize pixels = self.playerView.drawnPixels;
    CGSize tier = [AVPlayerBridge resolutionCapForPixels:pixels ladder:self.sourcePlaylist];
    return tier.width > pixels.width || tier.height > pixels.height ? tier.height : 0;
}

+ (CGSize)resolutionCapForPixels:(CGSize)pixels ladder:(NSString *)playlist {
    if (playlist == nil || pixels.width <= 0 || pixels.height <= 0) return pixels;
    static NSRegularExpression *resolution;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        resolution = [NSRegularExpression regularExpressionWithPattern:@"RESOLUTION=(\\d+)x(\\d+)" options:0 error:nil];
    });
    CGSize cap = CGSizeZero;
    for (NSTextCheckingResult *match in [resolution matchesInString:playlist options:0 range:NSMakeRange(0, playlist.length)]) {
        CGSize tier = CGSizeMake([playlist substringWithRange:[match rangeAtIndex:1]].doubleValue,
                                 [playlist substringWithRange:[match rangeAtIndex:2]].doubleValue);
        if (tier.width <= 0 || tier.height <= 0) continue;
        // How much the tier is enlarged to fit the layer. One within 2 % of it fills it, as on Android.
        CGFloat enlarged = MIN(pixels.width / tier.width, pixels.height / tier.height);
        if (enlarged <= 1 / 0.98 && (cap.height == 0 || tier.height < cap.height)) cap = tier;
    }
    // Where even the best tier doesn't fill the picture, this rules none of them out.
    return cap.height > 0 ? cap : pixels;
}

- (void)itemFailedToPlayToEnd:(NSNotification *)notification {
    if (notification.object == self.player.currentItem) self.itemGaveUp = YES;
}

// The end of the seekable range, or NaN unless the item has loaded and is live.
- (double)liveEdge {
    AVPlayerItem *item = self.player.currentItem;
    // An item that hasn't loaded has an indefinite duration too, but no seekable range.
    if (item == nil || !CMTIME_IS_INDEFINITE(item.duration)) return NAN;
    NSValue *last = item.seekableTimeRanges.lastObject;
    return last ? CMTimeGetSeconds(CMTimeRangeGetEnd(last.CMTimeRangeValue)) : NAN;
}

- (BOOL)isReadyToPlay {
    AVPlayerItem *item = self.player.currentItem;
    return item != nil && item.status == AVPlayerItemStatusReadyToPlay;
}

- (BOOL)hasIndefiniteDuration {
    AVPlayerItem *item = self.player.currentItem;
    return item != nil && CMTIME_IS_INDEFINITE(item.duration);
}

- (void)settleReload {
    // Playing with no seek under way: wherever the last one was going, playback is now
    // where it should be. A seek the system made, from the Picture in Picture window for
    // example, cuts ours short without ours ever arriving.
    if ([self isPlaybackActive] && ![self seekMayStillFinish]) self.seekTarget = kCMTimeInvalid;
    if (!CMTIME_IS_VALID(self.positionBeforeLiveReload)) return;
    AVPlayerItem *item = self.player.currentItem;
    if (item.status != AVPlayerItemStatusReadyToPlay) return;
    if (CMTIME_IS_NUMERIC(item.duration)) {
        [self seekToTime:self.positionBeforeLiveReload];
    } else if (item.seekableTimeRanges.count == 0) {
        return; // Not known yet.
    }
    self.positionBeforeLiveReload = kCMTimeInvalid;
}

- (void)reloadItem {
    CMTime position = self.player.currentTime;
    BOOL toLiveEdge = NO;
    if (CMTIME_IS_VALID(self.seekTarget)) {
        // The viewer moved, and AVPlayer hasn't got there. This outranks an unfinished
        // reload for the live edge too, as the move is the newer of the two.
        position = self.seekTarget;
        self.positionBeforeLiveReload = kCMTimeInvalid;
    }
    if (CMTIME_IS_VALID(self.positionBeforeLiveReload)) {
        // The last reload went for the live edge and hasn't got there.
        position = self.positionBeforeLiveReload;
        toLiveEdge = YES;
    } else if (self.reloadsAtLiveEdge && CMTIME_IS_NUMERIC(position)) {
        // AVPlayer pauses itself when it gives up, but the viewer didn't.
        BOOL paused = self.player.rate == 0 && ![self hasGivenUp];
        toLiveEdge = self.reloadsAtLiveEdge(CMTimeGetSeconds(position), [self liveEdge], paused);
    }
    self.positionBeforeLiveReload = toLiveEdge ? position : kCMTimeInvalid;
    if (self.audioOnlyURL) {
        [self installItem:[AVPlayerItem playerItemWithURL:self.audioOnlyURL]];
    } else if (self.sourcePlaylist) {
        [self loadMultivariantPlaylist:self.sourcePlaylist];
    } else if (self.sourceURL) {
        [self loadURL:self.sourceURL];
    }
    // A live stream starts at its edge by itself.
    if (toLiveEdge) {
        self.seekTarget = kCMTimeInvalid;
        return;
    }
    // Through our own seek, so that a second reload before the new item has loaded still
    // knows the position.
    if (CMTIME_IS_NUMERIC(position) && CMTimeGetSeconds(position) > 0) [self seekToTime:position];
}

- (BOOL)hasGivenUp {
    AVPlayerItem *item = self.player.currentItem;
    return item != nil && (self.itemGaveUp || item.status == AVPlayerItemStatusFailed);
}

- (void)play {
    if ([self hasGivenUp]) [self reloadItem];
    [self.player play];
}

- (void)reloadWithLadder:(NSString *)playlist {
    if (playlist) self.sourcePlaylist = playlist;
    [self reloadItem];
    [self.player play];
}

- (void)enterAudioOnly:(NSURL *)url {
    // AVPlayer pauses itself when it gives up, but the viewer didn't.
    BOOL playing = self.player.rate > 0 || [self hasGivenUp];
    self.audioOnlyURL = url;
    [self reloadItem];
    if (playing) [self.player play];
}

- (void)leaveAudioOnlyWithLadder:(NSString *)playlist {
    if (self.audioOnlyURL == nil) return;
    BOOL playing = self.player.rate > 0 || [self hasGivenUp];
    self.audioOnlyURL = nil;
    if (playlist) self.sourcePlaylist = playlist;
    [self reloadItem];
    if (playing) [self.player play];
}

- (BOOL)isAudioOnly { return self.audioOnlyURL != nil; }

- (double)loadProgress {
    AVPlayerItem *item = self.player.currentItem;
    double progress = 0;
    for (AVPlayerItemAccessLogEvent *event in item.accessLog.events) {
        if (event.numberOfBytesTransferred > 0) progress += event.numberOfBytesTransferred;
    }
    for (NSValue *value in item.loadedTimeRanges) {
        double seconds = CMTimeGetSeconds(value.CMTimeRangeValue.duration);
        if (isfinite(seconds)) progress += seconds;
    }
    return progress;
}
- (double)bytesTransferred {
    double bytes = 0;
    for (AVPlayerItemAccessLogEvent *event in self.player.currentItem.accessLog.events) {
        if (event.numberOfBytesTransferred > 0) bytes += event.numberOfBytesTransferred;
    }
    return bytes;
}
- (double)transferSeconds {
    double seconds = 0;
    for (AVPlayerItemAccessLogEvent *event in self.player.currentItem.accessLog.events) {
        if (event.transferDuration > 0) seconds += event.transferDuration;
    }
    return seconds;
}
- (void)pause { [self.player pause]; }
- (float)rate { return [self.player rate]; }
- (BOOL)isWaitingToPlay {
    return self.player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate;
}
- (void)setMuted:(BOOL)muted { [self.player setMuted:muted]; }

- (BOOL)isPlaybackActive {
    return self.player.timeControlStatus == AVPlayerTimeControlStatusPlaying;
}

- (BOOL)isStalled {
    AVPlayer *player = self.player;
    if (player.currentItem == nil) return NO;
    if (player.timeControlStatus != AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate) return NO;
    return ![player.reasonForWaitingToPlay isEqualToString:AVPlayerWaitingWithNoItemToPlayReason];
}

- (double)secondsBufferedAhead {
    AVPlayerItem *item = self.player.currentItem;
    if (item == nil) return 0;
    CMTime now = item.currentTime;
    if (!CMTIME_IS_NUMERIC(now)) return 0;
    for (NSValue *value in item.loadedTimeRanges) {
        CMTimeRange range = value.CMTimeRangeValue;
        if (CMTimeRangeContainsTime(range, now)) {
            double ahead = CMTimeGetSeconds(CMTimeSubtract(CMTimeRangeGetEnd(range), now));
            return isfinite(ahead) && ahead > 0 ? ahead : 0;
        }
    }
    return 0;
}

- (void)playImmediately {
    [self.player playImmediatelyAtRate:1.0f];
}

- (CMTime)duration {
    AVPlayerItem *item = self.player.currentItem;
    return item ? item.duration : kCMTimeInvalid;
}

- (CMTime)currentTime { return self.player.currentTime; }
- (void)seekToTime:(CMTime)time {
    self.pendingSeeks += 1;
    self.lastSeekStart = CFAbsoluteTimeGetCurrent();
    self.seekTarget = time;
    self.newestSeek += 1;
    NSUInteger seek = self.newestSeek;
    __weak AVPlayerBridge *weakSelf = self;
    // AVPlayer calls back once per seek: finished, or not when a later seek or a new
    // item interrupts it. Either way that seek is over.
    [self.player seekToTime:time completionHandler:^(BOOL finished) {
        dispatch_async(dispatch_get_main_queue(), ^{
            AVPlayerBridge *bridge = weakSelf;
            if (bridge == nil) return;
            if (bridge.pendingSeeks > 0) bridge.pendingSeeks -= 1;
            // One that a newer seek cut short says nothing about where that one is going.
            if (finished && seek == bridge.newestSeek) bridge.seekTarget = kCMTimeInvalid;
        });
    }];
}

// NO after 15 s, in case AVPlayer never calls back.
- (BOOL)seekMayStillFinish {
    return self.pendingSeeks > 0 && CFAbsoluteTimeGetCurrent() - self.lastSeekStart < 15.0;
}

- (BOOL)isSeeking {
    if ([self seekMayStillFinish]) return YES;
    // Without a connection a seek waits for as long as that lasts, or ends unfinished as
    // AVPlayer gives up. The reload that follows still goes to its target.
    return CMTIME_IS_VALID(self.seekTarget) && ![self isPlaybackActive];
}

- (id)addPeriodicTimeObserverForInterval:(CMTime)interval
                                   queue:(dispatch_queue_t)queue
                              usingBlock:(void (^)(CMTime time))block {
    return [self.player addPeriodicTimeObserverForInterval:interval
                                                     queue:queue
                                                usingBlock:block];
}

- (void)removeTimeObserver:(id)observer {
    [self.player removeTimeObserver:observer];
}

- (void)replaceCurrentItemWithItem:(AVPlayerItem *)item {
    if (item == nil) self.ladderLoader = nil;
    [self.player replaceCurrentItemWithPlayerItem:item];
}

- (UIView *)createPlayerView {
    AVPlayerBridgeView *view = [[AVPlayerBridgeView alloc] initWithFrame:CGRectZero];
    view.playerLayer = self.playerLayer;
    view.zoomScale = 1;
    view.clipsToBounds = YES;
    view.userInteractionEnabled = NO;
    // Compose draws its black backdrop on its own canvas and leaves a hole where
    // this view goes, so anything this view leaves transparent shows the window
    // behind it: white in the light theme, around the picture and before its first
    // frame (#181). The player layer has no background, so its letterbox shows
    // this black too.
    view.backgroundColor = UIColor.blackColor;
    [view.layer addSublayer:self.playerLayer];
    __weak AVPlayerBridge *weakSelf = self;
    view.drawnPixelsChanged = ^{
        [weakSelf capResolutionOfItem:weakSelf.player.currentItem];
    };
    self.playerView = view;
    return view;
}

- (void)setVideoZoomScale:(float)scale offsetX:(float)offsetX offsetY:(float)offsetY {
    AVPlayerBridgeView *view = self.playerView;
    view.zoomScale = scale;
    view.zoomOffset = CGPointMake(offsetX, offsetY);
    [view setNeedsLayout];
    [view layoutIfNeeded];
}

// Quality / Rendition controls

- (double)preferredPeakBitRate {
    AVPlayerItem *item = self.player.currentItem;
    if (!item) return 0.0;
    return item.preferredPeakBitRate;
}

- (void)setPreferredPeakBitRate:(double)preferredPeakBitRate {
    AVPlayerItem *item = self.player.currentItem;
    if (item) {
        item.preferredPeakBitRate = preferredPeakBitRate;
    }
}

- (void)setVideoEnabled:(BOOL)enabled {
    AVPlayerItem *item = self.player.currentItem;
    if (!item) return;
    for (AVPlayerItemTrack *track in item.tracks) {
        if ([track.assetTrack.mediaType isEqualToString:AVMediaTypeVideo]) {
            track.enabled = enabled;
        }
    }
}

// Metrics

- (CGSize)videoSize {
    AVPlayerItem *item = self.player.currentItem;
    if (!item) return CGSizeZero;
    return item.presentationSize;
}

- (float)videoFrameRate {
    for (AVPlayerItemTrack *track in self.player.currentItem.tracks) {
        if (track.currentVideoFrameRate > 0) return track.currentVideoFrameRate;
    }
    return 0;
}

- (double)indicatedBitRate {
    return self.player.currentItem.accessLog.events.lastObject.indicatedBitrate;
}

- (CMTime)bufferedDuration {
    AVPlayerItem *item = self.player.currentItem;
    if (!item || item.loadedTimeRanges.count == 0) return kCMTimeZero;
    CMTimeRange timeRange = [item.loadedTimeRanges.firstObject CMTimeRangeValue];
    return CMTimeAdd(timeRange.start, timeRange.duration);
}

@end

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

@interface AVPlayerBridgeView : UIView
@property (nonatomic, strong) AVPlayerLayer *playerLayer;
@property (nonatomic, assign) CGFloat zoomScale;
@property (nonatomic, assign) CGPoint zoomOffset;
// The pixels the player layer covers on screen, zoom included; zero until the
// view is laid out in a window.
@property (nonatomic, assign) CGSize resolutionCap;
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

    // Cap ABR to the pixels the picture is drawn at. Every tier has the
    // picture's aspect, so a tier fits the aspect-fit layer exactly when it fits
    // the picture inside it. AVPlayer has a display-size cap of its own, but
    // before layout it measures the layer in points, which starts a 3x screen on
    // the 160p tier; a cap set on the item replaces that guess.
    if (self.window == nil) return;
    CGFloat scale = self.traitCollection.displayScale;
    CGSize size = self.playerLayer.frame.size;
    if (scale <= 0 || size.width <= 0 || size.height <= 0) return;
    CGSize cap = CGSizeMake(ceil(size.width * scale), ceil(size.height * scale));
    if (CGSizeEqualToSize(cap, self.resolutionCap)) return;
    self.resolutionCap = cap;
    self.playerLayer.player.currentItem.preferredMaximumResolution = cap;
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
// Set from whichever thread posts the notification.
@property (atomic, assign) BOOL itemGaveUp;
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

+ (void)capturePreviewFrameForURL:(NSURL *)url
                            atTime:(CMTime)time
                        completion:(PreviewFrameCallback)completion {
    dispatch_async(dispatch_get_main_queue(), ^{
        AVPlayerItem *item = [AVPlayerItem playerItemWithURL:url];
        NSDictionary *settings = @{
            (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_32BGRA),
        };
        AVPlayerItemVideoOutput *output = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:settings];
        [item addOutput:output];

        AVPlayer *player = [AVPlayer playerWithPlayerItem:item];
        CIContext *context = [CIContext contextWithOptions:nil];
        __block BOOL didComplete = NO;
        __block NSUInteger attempts = 0;
        __block void (^copyFrame)(void);

        void (^finish)(UIImage *, NSError *) = ^(UIImage *image, NSError *error) {
            if (didComplete) return;
            didComplete = YES;
            copyFrame = nil;
            [player pause];
            completion(image, error);
        };

        copyFrame = ^{
            CMTime itemTime = item.currentTime;
            if ([output hasNewPixelBufferForItemTime:itemTime]) {
                CVPixelBufferRef pixelBuffer = [output copyPixelBufferForItemTime:itemTime itemTimeForDisplay:nil];
                if (pixelBuffer != NULL) {
                    CIImage *ciImage = [CIImage imageWithCVPixelBuffer:pixelBuffer];
                    CGImageRef cgImage = [context createCGImage:ciImage fromRect:ciImage.extent];
                    CVPixelBufferRelease(pixelBuffer);
                    if (cgImage != NULL) {
                        UIImage *image = [UIImage imageWithCGImage:cgImage];
                        CGImageRelease(cgImage);
                        finish(image, nil);
                        return;
                    }
                }
            }

            attempts += 1;
            if (attempts >= 40) {
                NSError *error = [NSError errorWithDomain:@"PreviewFrameEngine"
                                                     code:1
                                                 userInfo:@{NSLocalizedDescriptionKey: @"Timed out waiting for a decoded video frame."}];
                finish(nil, error);
                return;
            }
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.05 * NSEC_PER_SEC)), dispatch_get_main_queue(), copyFrame);
        };

        [player seekToTime:time
            toleranceBefore:kCMTimeZero
             toleranceAfter:kCMTimeZero
          completionHandler:^(BOOL finished) {
            if (!finished) {
                NSError *error = [NSError errorWithDomain:@"PreviewFrameEngine"
                                                     code:2
                                                 userInfo:@{NSLocalizedDescriptionKey: @"AVPlayer could not seek to the preview position."}];
                finish(nil, error);
                return;
            }
            [player play];
            copyFrame();
        }];

        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(3.0 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            if (!didComplete) {
                NSError *error = [NSError errorWithDomain:@"PreviewFrameEngine"
                                                     code:3
                                                 userInfo:@{NSLocalizedDescriptionKey: @"Timed out preparing the video preview."}];
                finish(nil, error);
            }
        });
    });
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
        _playerLayer = [AVPlayerLayer playerLayerWithPlayer:_player];
        _playerLayer.videoGravity = AVLayerVideoGravityResizeAspect;
        _ladderLoaderQueue = dispatch_queue_create("apollo.ladder-playlist", DISPATCH_QUEUE_SERIAL);
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(itemFailedToPlayToEnd:)
                                                     name:AVPlayerItemFailedToPlayToEndTimeNotification
                                                   object:nil];
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(rateDidChange:)
                                                     name:AVPlayerRateDidChangeNotification
                                                   object:_player];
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
    item.preferredMaximumResolution = self.playerView.resolutionCap;
    self.itemGaveUp = NO;
    [self.player replaceCurrentItemWithPlayerItem:item];
}

- (void)itemFailedToPlayToEnd:(NSNotification *)notification {
    if (notification.object == self.player.currentItem) self.itemGaveUp = YES;
}

// The system's own play buttons, such as the one in the Picture in Picture window,
// start the AVPlayer without calling -play. On an item it has given up on, that
// leaves it waiting for ever.
- (void)rateDidChange:(NSNotification *)notification {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (self.player.rate > 0 && [self hasGivenUp]) [self play];
    });
}

- (void)reloadItem {
    CMTime position = self.player.currentTime;
    if (self.sourcePlaylist) {
        [self loadMultivariantPlaylist:self.sourcePlaylist];
    } else if (self.sourceURL) {
        [self loadURL:self.sourceURL];
    }
    if (CMTIME_IS_NUMERIC(position) && CMTimeGetSeconds(position) > 0) [self.player seekToTime:position];
}

- (BOOL)hasGivenUp {
    AVPlayerItem *item = self.player.currentItem;
    return item != nil && (self.itemGaveUp || item.status == AVPlayerItemStatusFailed);
}

- (void)play {
    if ([self hasGivenUp]) [self reloadItem];
    [self.player play];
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

- (void)seekToTime:(CMTime)time { [self.player seekToTime:time]; }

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
    [view.layer addSublayer:self.playerLayer];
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

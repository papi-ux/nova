# Client upscaling on Android

**Client upscaling** reconstructs a stream that is smaller than the screen at
screen size on the device's GPU, with AMD FidelityFX Super Resolution 1 (FSR 1)
or Snapdragon Game Super Resolution 1 (SGSR 1). It is for ordinary H.264, HEVC
and AV1 streams decoded by MediaCodec (#352). It is off by default, and only
Nova Beta and debug builds offer it while its GPU pass is qualified on devices.
PyroWave keeps its own **SGSR 1 upscaling (experimental, PyroWave SDR)** setting
(#304); this one never applies to a PyroWave stream.

It adds a GPU pass to every frame. Nothing here claims a sharper, faster or
lower-power picture: quality, colour, latency and power have not yet been
measured on devices, and a comparison needs the same scene, stream size,
bitrate, codec and frame rate with the setting off and on.

## When it is used

Set **Client upscaling** under Settings, Client Stream Defaults: Off, FSR 1 or
SGSR 1. It applies from the next stream. A stream is upscaled only when all of
these hold:

- The stream is 8-bit SDR H.264, HEVC or AV1. HDR, 10-bit and PyroWave streams
  play directly.
- The scale mode is Fit or Stretch. Fill plays directly.
- The output is larger than the stream in both directions. Native-size and
  downscaled streams play directly.
- In Fit, the stream and its fitted view have the same shape, by the same rule
  PyroWave's upscaler uses.
- The device has GLES 3 external-texture sampling and an 8-bit window surface,
  the shaders compile, and the decoder accepts the texture's surface.
- With host source-time pacing active, the EGL window must also accept the
  presentation timestamp chosen for each frame. If it cannot, Nova returns to
  direct output after the upscaler releases the window.

When the Stats Overlay is on and an upscaler was chosen, it says whether the
upscaler is in use, the stream and output sizes, and an estimate of the time
from the decoder handing a frame over to the GPU completing its upscaled draw,
or the reason it is not used. The log has one line per session starting
`MediaCodec upscaler:`, with the window the decision was made against.

The decision is made once, from the window as it is when the stream's surface
is sized while the stream screen is being created. That is before the view is
measured and before an orientation the stream screen asks for has taken effect,
the same reading PyroWave's upscaler makes. A phone held upright when a
landscape stream starts is therefore decided against the upright window, and
usually reports "The stream is not smaller than the window at launch" although the landscape view
would qualify. Nothing is decided again when the device turns: the buffer keeps
its size for the session and the compositor scales it into the new view. Fit
takes the whole window, so a view kept clear of a display cutout can be smaller
than the buffer.

## How it works

`MediaCodecUpscalerPolicy` decides before the stream starts, from the setting,
the scale mode and the window, with PyroWave's own geometry
(`PyroWaveScalerPolicy.outputSize` and `aspectMatches`). An eligible session asks
Game for a stream buffer the size of the output instead of the stream; nothing
else about the stream changes.

`MediaCodecDecoderRenderer` then checks the negotiated format and size
(`MediaCodecUpscalerPolicy.admit`) and builds a `MediaCodecGlesUpscaler`. The
decoder writes into a SurfaceTexture the upscaler owns. On its own thread, the
upscaler draws each frame into the stream's surface through an EGL window
surface: FSR 1 as EASU into an output-size texture followed by RCAS, SGSR 1 in
one pass. A frame is drawn once the previous draw has completed, which a fence
reports, so GPU work never queues behind the stream. A newer frame replaces one
still waiting, and those replacements are counted.

With source-time pacing, each scheduled frame keeps its target refresh time
through the texture handoff and EGL swap. Codec frame-rendered feedback is
available on the direct path. During upscaling the codec feeds a texture, so
Nova omits that feedback from its presentation report.

Input, touch and the view's geometry are unchanged: they follow the view, not
the buffer. Display rotation is still the compositor's. A stream the decoder
receives turned for portrait plays directly.

The shaders work in the frame's own coordinates and reach the decoder's buffer
through the texture's transform, which carries the decoder's crop and any flip.
AOSP builds that transform for bilinear blits, and shrinks a crop smaller than
its buffer by a texel at each end (half a texel for the RGB formats it lists):
`computeTransformMatrix` in `libs/nativedisplay/surfacetexture/SurfaceTexture.cpp`
and `libs/gui/GLConsumerUtils.cpp`, frameworks/native at
`4f463a6b1de9198963dc6aff74154a504ba3f8f6`. With a 1080-row picture in a
1088-row buffer that moves rows by up to one, which FSR 1's texel-exact reads
turn into repeated and lost lines. `MediaCodecUpscalerTextureTransform` solves
AOSP's formula for each axis, finds the buffer size and crop start that explain
the matrix, and takes the shrink out, so every tap lands on a texel centre; an
uncropped axis is left as it is. A transform the formula does not explain, such
as a rotation, stops the upscaler rather than sampling by a guess. Without the
shrink, a driver that filters chroma bilinearly may mix colour from beyond the
crop into the outermost row or column of a 4:2:0 picture, which the shrink was
there to avoid; that has not been looked at on devices.

## Falling back

Whatever stops the upscaler, the stream continues with direct output for the
rest of the session only once the upscaler has confirmed that it let go of the
stream's surface; it is never rebuilt behind the player's back. If that release
cannot be confirmed in time, there is no fallback: setup fails, or the running
session ends with error code -352 (see Surface ownership). Streams refused
before an upscaler is built, as in the list above, simply play directly.

| Situation | Reason the Stats Overlay gives, once the stream continues directly |
| --- | --- |
| HDR or 10-bit negotiated, reported by the decoder or switched on by the host | HDR and 10-bit play directly |
| Native or larger stream | The stream is not smaller than the window at launch |
| No GLES 3 external sampling or 8-bit window, a shader or setup failure, a three-second start timeout, or a decoder that refuses the texture | This device's GPU check failed |
| A texture transform the upscaler cannot interpret, such as a rotation | The decoder's picture layout isn't supported |
| The decoder's picture or the window's buffer changes size | Stopped after the picture size changed |
| Hand-over-to-GPU-completion times over the frame budget, sustained; a frame stuck in the upscaler; or most frames replaced for two seconds | Stopped after client upscaling fell behind; reconnect to retry |
| A GL or EGL error | Stopped after a GPU error; reconnect to retry |
| Any of these, when the upscaler's release of the stream's surface is not confirmed within two seconds | None: the stream does not continue; setup fails or the session ends with error code -352 |

`MediaCodecUpscalerHealth` holds the bounded rules. The budget is one frame of
the slower of the stream and the panel. After eight warm-up frames, six more
frames over budget than comfortably under it is too slow. A frame in flight
longer than six budgets, or a second while warming up, is a stall. Two
one-second windows in a row in which fewer than half the frames that could have
been drawn were drawn is an overload; a stream faster than the panel is not.

The time it measures runs from the decoder handing a frame over to the GPU
completing its upscaled draw, as the upscaler's thread sees it: the hand-over,
any wait behind the previous draw, the draw, the swap call, GPU queueing behind
other work and up to one polling interval. It estimates how long the upscaler
holds a frame. It is not the pass's GPU time alone, nor a scanout or end-to-end
latency, and a frame that waited behind the one before it counts with its wait.

The decoder's own faults are kept out of these rules. A frame the decoder fails
to hand over is struck from the upscaler's books, and a flush, stop, reset or
release of the decoder clears what was still owed, so a decoder recovery is
never reported as the upscaler falling behind. An output format change is
checked in every pacing mode, including the low-delay drain.

## Surface ownership

A surface takes one producer at a time, so `MediaCodecUpscalerRoute` hands the
surfaces over in order:

- The upscaler is closed only after a stop, reset or release of the decoder has
  returned, never while the decoder writes into the texture, and never after one
  that threw.
- Closing waits up to two seconds for the upscaler's own thread to tear down,
  after whatever that thread is doing, including a start still inside
  `eglCreateWindowSurface`. It confirms the release only when that teardown has
  run and the EGL window on the stream's surface was destroyed, or never made;
  nothing can make one afterwards. A timeout is not a release.
- The stream's surface goes to a decoder only once no upscaler holds it: none
  was built, or the close confirmed the release. A failed upscaler stays the
  owner until then, including one whose start timed out.
- When a close cannot confirm the release, the upscaler is kept, with its
  teardown still queued to run whenever its thread is free, and no decoder is
  given the stream's surface for the rest of the session. Setup fails, or a
  running session ends with error code -352, instead of risking two producers on
  one surface. A teardown that finishes later is noted at cleanup and changes
  nothing else.
- A failure while the decoder writes into the texture restarts the decoder, as
  an HDR change does, and drops frames until it has.
- When the stream's surface is about to be destroyed, the upscaler stops drawing
  into it at once and keeps its texture until the decoder is released.

## Provenance

The design follows Nightjar's GLES upscaler (RamazanKara/nightjar at
`0659cd2e627e44c5861f287831456cf3ce2d71b9`, GPL-3.0, the licence Nova itself is
under). Each adapted Kotlin file names the Nightjar file and its SHA-256.

- `assets/upscaling/easu.frag` and `rcas.frag` are Nightjar's FP32 GLES port of
  AMD's FSR 1 (`ffx_fsr1.h` v1.20210629 at
  `a21ffb8f6c13233ba336352bdff293894c706575`, MIT). RCAS uses one stop of
  sharpness in AMD's unit, the strength Nightjar's default gives.
- `assets/upscaling/sgsr1.frag` is Qualcomm's SGSR 1 mobile shader
  (`d926f074bcb9d714e179f1ce0fcb9ee2eeb5074e`, BSD-3-Clause), with the arithmetic
  of Nova's PyroWave port statement for statement and Nightjar's external-texture
  sampling. Edges are found on luma computed with the coefficients of the colour
  space the session asked the host for. The RGB they are applied to is the GPU
  driver's conversion of the external texture, whose matrix and range the
  driver chooses, and need not use those coefficients. Edge sharpness is
  Qualcomm's default of 2.0, as PyroWave's.
- The APK carries `assets/licenses/NOTICE-FSR1.txt` and
  `assets/licenses/NOTICE-SGSR1-GLES.txt` with the full notices, upstream
  revisions and hashes. PyroWave's own notice is unchanged.

## What is checked, and what is not

JVM tests hold the policy, the health rules, the frame bookkeeping and the
surface ownership to their cases with fakes. They read SGSR 1's texel loads out
of the shader and run them through Nova's CPU model of PyroWave's gathers on
noise, steps and lines, read EASU's loads out of the shader and check they land
on the texels AMD's layout names, compare the constants with AMD's formulas,
and hold the renderer to its hand-over order and the notices to their sources.
They also build texture transforms with a port of AOSP's formula, cropped,
shrunk, offset and flipped, and check each frame texel then lands on its buffer
texel, that an uncropped transform is unchanged, and that a rotation or a
crop the formula cannot explain is refused; and they run the low-delay drain
against a format change.

None of that runs the GPU. A device's pixels, colour (the GPU's conversion of
the decoder's picture to RGB may not match the compositor's on every driver),
latency, frame pacing, power and thermal behaviour, and the fallback paths on
real drivers each need their own physical qualification before any claim
about them.

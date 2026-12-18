# TM/TC module
This module provides support to parse and build CCSDS TM frames, TC frames, AOS frames, Space Packets and full FARM/FOP implementation for COP-1. It allows encoding/decoding of space packets into TM frames, TC frames or AOS frames. It also provides some basic encodings (e.g. CLTU encoding/decoding, randomization, FECF encoding/checking, Reed-Solomon encoding, detection and correction).

## Getting started
### Data link frames
The eu.dariolucia.ccsds.tmtc.datalink package contains:
- Java objects to construct TM frames, TC frames and AOS frames using a Builder pattern;
- Java objects to access the header fields and contents of TM frames, TC frames and AOS frames;
- Java object to send TM frames, TC frames and AOS frames, constructed from user data bytes or space packets as per allocated virtual channel;
- Java object to receive TM frames, TC frames and AOS frames, extracting user data bytes or reconstructing space packets as per allocated virtual channel;
- A set of utility classes to exploit the Java Stream approach and the Java 9 Reactive Stream paradigm introduced in Java 9.

### Common virtual-channel sender

`AbstractVirtualChannelSender<F>` provides the shared packet dispatch and
`IVirtualChannelSenderOutput<F>` registration API. `TmVirtualChannelSender`,
`TcVirtualChannelSender`, and `AosVirtualChannelSender` extend
`AbstractTmTcAosVirtualChannelSender`, which provides their frame buffering,
pull mode, and protocol-specific access methods. The Space Packet flat mapper
can also dispatch through `UslpVirtualChannelSender`. Bitstream and raw-data sender
mappers take the TM/TC/AOS-specific sender type.

### USLP frame codec

`UslpTransferFrame` and `UslpTransferFrameBuilder` parse and build ordinary fixed- and
variable-length frames, plus managed Annex D truncated frames as specified by [CCSDS 732.1-B-3](https://ccsds.org/Pubs/732x1b3e1.pdf).
Supply a `UslpFrameConfiguration` with the exact or maximum frame length, Insert Zone
length, FECF and OCF policies, and the counter width for each service class. Select the
configuration for the incoming VC before decoding. The decoder takes one complete frame.

```java
UslpFrameConfiguration profile = new UslpFrameConfiguration(
        false, 1024, 0, true, UslpFrameConfiguration.OcfPolicy.OPTIONAL, 0, 0);

UslpTransferFrame frame = new UslpTransferFrameBuilder(profile)
        .setAddress(0x8123, false, 7, 0)
        .setDataZone(UslpTransferFrame.ConstructionRule.UNSEGMENTED, 0, -1, packetBytes)
        .build();

UslpTransferFrame decoded = UslpTransferFrame.decodingFunction(profile).apply(frame.getFrame());
if (decoded.isValid()) {
    byte[] dataZone = decoded.getDataZoneCopy();
}
```

Here, `packetBytes` contains a complete packet and UPID 0 identifies packet data. For
fixed-length rules the pointer is an unsigned TFDZ-relative offset, with `0xFFFF` indicating
no applicable boundary. The builder requires the complete TFDZ, including any fixed-length
fill. `getDataFieldCopy()` includes the TFDF header. A malformed header raises
`IllegalArgumentException`. An FECF mismatch is reported by `isValid()`.

The frame codec exposes the TFDZ to the channel services below. For an
SDLS-protected frame, the codec exposes the wire metadata and defers TFDF parsing
until the application supplies the decoded TFDF.

### USLP VC and MAP Packet services

Use one `UslpVirtualChannelSender` per VC to share frame counters across its MAPs.
`sendVcPackets` uses MAP ID zero. `sendMapPackets` takes the configured MAP ID.
A send call publishes an entire batch to registered frame listeners in
transmission order and returns those same frames. Shared `dispatch` uses the
sequence-controlled VC Packet service on MAP ID zero. Use the constructor
overload with Insert Zone and OCF suppliers when that dispatch path requires
them. Fixed-length `dispatch` retains a partially filled frame across calls.
The packet flat mapper can return an empty stream when the input only fills
part of a frame. Call `flush()` to publish the final frame with idle fill
before using explicit send methods on the same sender. Explicit batches leave
no pending frame and report zero buffered bytes. Fixed frames pack
Space and Encapsulation Packets across frame boundaries and fill the final
unused space with an Encapsulation Idle Packet. Variable frames carry one
complete packet or one segment. Supply the Insert Zone and OCF bytes for
the batch when required by the frame profile.

```java
UslpFrameConfiguration profile = new UslpFrameConfiguration(
        true, 256, 0, true, UslpFrameConfiguration.OcfPolicy.FORBIDDEN, 1, 1);
UslpVirtualChannelSender sender = new UslpVirtualChannelSender(profile, 0x8123, false, 7);
AbstractVirtualChannelReceiver<UslpTransferFrame> receiver =
        new UslpVirtualChannelReceiver(0x8123, false, 7, 65542, 3);
receiver.register(new IVirtualChannelReceiverOutput() {
    @Override
    public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame,
                                     byte[] packet, boolean qualityIndicator) {
        handlePacket(((UslpTransferFrame) firstFrame).getMapId(), new SpacePacket(packet, qualityIndicator));
    }
});
List<UslpTransferFrame> frames = sender.sendMapPackets(
        3, List.of(spacePacket), false, new byte[0], null);
frames.forEach(receiver);
```

For a live link, feed the receiver with complete decoded frames in link order.
It accepts variable frames with multiple complete packets, filters idle packets,
and reports interruptions via `gapDetected`. The overload with `long` counters
retains the full USLP counter range and uses `-1` for an unknown count. When
the interrupted packet's declared length is known, the packet callback reports
false quality, the received prefix, and a zero-filled tail. Its `PacketGap`
starts at the end of the received prefix and uses `-1` for the unknown gap
length. If the header is too short to determine the length, only the gap is
reported. Fixed-frame recovery uses the next First Header Pointer. Variable-frame recovery uses the next start
segment or unsegmented block. Expedited and sequence-controlled continuity are
tracked independently. Configure a nonzero counter width for packets that span
frames. Without a counter, the service carries complete packets within one frame.
Omit the receiver's MAP IDs for VC Packet service on MAP ID zero.

The shared transfer-frame getters `getSpacecraftId()`, `getDataFieldStart()` and
`getOcfStart()` now return `int`. `getVirtualChannelFrameCount()` returns `long`, with
USLP returning `-1` when the field is absent. Recompile downstream consumers against
the new signatures.

### USLP Access and Octet Stream services

`UslpVirtualChannelSender` shares one pair of VC counters across Packet, Access, and
Octet Stream services. Use `sendVcAccess` for the VC endpoint on MAP zero,
`sendMapAccess` for a configured MAP, and `sendMapOctetStream` for a
variable-length MAP Octet Stream. Fixed-length Access frames use the Last Valid
Octet Pointer and zero fill beyond it. Variable-length Access uses the start,
continuation, last, and unsegmented construction rules.

Configure each receive endpoint with a `UslpVirtualChannelReceiver.Service`.
Register an `IVirtualChannelReceiverOutput` to receive complete Access SDUs
through `accessSduExtracted` or Octet Stream chunks through
`octetStreamDataExtracted`. After a loss, the receiver reports a gap and
discards an incomplete Access SDU whose length is unknown. The next valid
Access start or standalone SDU resumes delivery. Octet Stream reception
continues with the next received chunk.

```java
UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(
        0x8123, false, 7, Map.of(3, UslpVirtualChannelReceiver.Service.ACCESS), 65536);
receiver.register(new IVirtualChannelReceiverOutput() {
    @Override
    public void accessSduExtracted(AbstractVirtualChannelReceiver<?> vc,
                                   UslpTransferFrame firstFrame, byte[] sdu) {
        handleAccess(firstFrame.getMapId(), sdu);
    }
});
sender.sendMapAccess(3, sdu, false, new byte[0], null).forEach(receiver);
```

### USLP frame services and idle frames

- `UslpTransferFrameBuilder.completeMasterChannelFrame` and
  `completeVirtualChannelFrame` apply managed fields and calculate the FECF for
  external frame submissions. Reserve the managed Insert Zone and any required
  OCF in fixed-length submissions.
- Configure a fixed-length `UslpVirtualChannelSender` on VC 63 and call
  `dispatchIdle` when the physical channel scheduler needs an Only Idle Data
  frame. Frames are published on MAP zero through `IVirtualChannelSenderOutput`.
  USLP uses the sender's continuous Annex H PN sequence for the data zone.
  The two-argument overload supplies per-frame Insert Zone and OCF bytes.
- A variable-length VC can opt into Annex D with a managed truncated length
  from 6 to 32 octets. `sendTruncatedMapAccess` sends one complete expedited
  MAP Access SDU sized to fill the truncated data zone. The implicit service
  uses no ordinary VC counter, Insert Zone, OCF, or FECF. With SDLS enabled,
  the managed truncated length is 28 to 32 octets.

The wire rules follow [CCSDS 732.1-B-3](https://ccsds.org/Pubs/732x1b3e1.pdf).

### Space Data Link Security

`SecurityProcessor.Sender<F>` and `SecurityProcessor.Receiver<F>` accept a
concrete transfer-frame type. Use them in the application pipeline after
frame assembly on transmission and after wire validation and any FARM
acceptance checks on reception. The VC classes, frame builders and frame
decoders use only the managed wire layout and opaque field bytes.

The optional association classes implement the baseline profiles from
[CCSDS 355.0-B-2](https://ccsds.org/Pubs/355x0b2.pdf) Annex E.

| Frame | Association | Profile | Security header / trailer |
| --- | --- | --- | --- |
| TM | `TmSecurityAssociation` | E1 AES-256-GCM | 14 / 16 octets |
| TC | `TcSecurityAssociation` | E2 AES-256-CMAC authentication | 6 / 16 octets |
| AOS | `AosSecurityAssociation` | E3 AES-256-GCM | 14 / 16 octets |
| USLP | `UslpSecurityAssociation` | E4 AES-256-GCM | 14 / 16 octets, or 6 / 16 with the Annex D layout |

For AOS GCM, `AosSecurityAssociation.configure` selects an opaque wire data
field so the frame can be routed using its clear header before SDLS. The
plaintext frame returned by the processor exposes the M-PDU or B-PDU pointer.
With a custom AOS layout, configure the pointer interpretation using
`AosFrameConfiguration.withDataFieldReadable`. Clear and authentication-only
layouts may read the pointer directly.

Each association's `configure` method sets the required field lengths.
Use separate state for each managed association and direction. The application
selects the association by channel and SPI as appropriate and is responsible
for persisting sequence or IV state. Implement the typed processor interfaces
for mission-specific algorithms or authentication masks.

`receiver.processSecurityFrame(wire)` returns a new frame of the same type.
The data field in its byte array and accessors contains plaintext, and an
included FECF is recalculated over that local frame. The method retains the
received security fields and frame annotations. The retained tag belongs to
the original protected frame. Keep the original frame for wire-level
inspection and pass the plaintext frame to the VC receiver.
`receiver.processSecurity(wire)` continues to provide the plaintext bytes alone.

### USLP Space Data Link Security

Set `UslpFrameConfiguration.withSecurityLengths(...)` to the managed header and
trailer lengths. The decoder and frame expose these fields and the wire TFDF
as opaque bytes. `UslpTransferFrame.decodingFunction` accepts a single layout or
a lookup using the first four header octets, including MAP ID. The builder can
assemble a complete externally supplied wire TFDF with `setSecurity` and
`buildWithWireDataField`.

The VC sender samples Insert Zone, OCF and opaque security field suppliers
for each generated frame. The security field suppliers receive the managed
length of their respective field, which can differ for truncated frames.
To apply SDLS downstream, supply reserved fields of those lengths, for example
`byte[]::new`, and pass the assembled frame to
`processor.protect(frame)` before channel coding.
The application selects the processor and reports security failures.

On reception, the application checks `isValid()`, routes the decoded frame
through FARM where configured, and selects a `SecurityProcessor.Receiver<UslpTransferFrame>`
for protected frames. Deliver the frame returned by `processSecurityFrame`
to `UslpVirtualChannelReceiver`. Handle security verification or clear-TFDF parsing
failures in the application before delivering data to the VC. The receiver
reports service data and gaps in the frames it receives.

`UslpSecurityAssociation.configure(profile)` is an optional shortcut for the
[CCSDS 355.0-B-2](https://ccsds.org/Pubs/355x0b2.pdf) Annex E4 profile. Its
sender and receiver implement AES-256-GCM with a 16-octet tag and an
incrementing IV. Ordinary headers carry the 16-bit SPI and the complete 96-bit
IV. Annex D protected frames use a six-octet header and a sixteen-octet trailer.
The optional Annex D processor uses an agreed 64-bit prefix and transmits the
SPI and the low 32 IV bits. Use distinct association state and unique IV ranges
per key across directions and formats. Persist the transmit IV high-water mark
before releasing frames or reserve it in advance. Restore receive state after
restart to preserve replay protection.

### USLP COP-1

Enable COP-1 on the managed VC with `UslpFrameConfiguration.withCop1()`. The
sequence-controlled count must be one octet. The same FOP and FARM state machines
serve TC and USLP. The USLP frame codecs continue to support wider managed
counters for COP-none.

- On transmission, configure `FopEngine`
  separately from the VC sender. Supply an admission predicate for the managed
  address and layout, and factories for Unlock and Set V(R) using
  `UslpTransferFrameBuilder`. Submit the frames assembled by the sender to
  `FopEngine.transmit` in generation order. In the FOP first-release finalizer,
  apply the assigned AD count using `withCop1FrameCount`. The finalizer receives
  `-1` for bypass frames. Assign BC and BD counts from the same expedited counter
  if that field is present. For secured user frames, apply SDLS to the frame
  with its final header fields and send the finalized FOP output to channel
  coding. Annex E4's baseline AAD retains the VC ID, MAP ID and SPI. The VC
  frame count is outside that mask. A mission-specific processor can use a
  different mask. Retransmissions reuse the finalized wire frame. Route
  received CLCWs to `FopEngine.clcw`.
- If preparation of Unlock or Set V(R) fails after directive acceptance, the
  FOP reports a negative confirmation and an `LLIF` alert. The FOP stays in
  the initial state and can accept another initialization directive.
- A runtime exception from the FOP output callback follows the lower-layer
  rejection path. The FOP reports `LLIF` and releases the output for the
  affected frame type. The application can reinitialize AD service, retry
  a BC initialization command, or submit the next expedited frame.
- On reception, configure a `FarmEngine`
  with an admission predicate for the managed VC. Check the FECF status and
  managed address and layout before admission. Submit decoded wire frames to
  `FarmEngine.frameArrived` and use the FARM output for accepted user data.
  Apply receive-side SDLS with `processSecurityFrame` before forwarding
  plaintext frames to `UslpVirtualChannelReceiver`. The received frame's
  FECF validates its wire bytes. The processor computes a separate FECF for
  the local plaintext image when the field is present. Use the FARM's CLCW
  for FARM acceptance reporting. A downstream output exception is reported
  through `IFarmObserver.deliveryFailed`, and the FARM continues delivering
  subsequent accepted frames. Dispose both COP-1 engines when their
  endpoints are retired.
- Set V(R) can restart the sequence-controlled stream at a previously used
  count. At the application boundary, track changes to the
  `FarmEngine.ANNOTATION_SEQUENCE_EPOCH` annotation on accepted
  sequence-controlled frames, treating its absence as the initial epoch.
  Pass the first frame delivered to the VC in a new epoch to
  `receiver.processFrame(frame, true)` to restart reassembly for that service
  class and report any interrupted data. The plaintext frame preserves the frame annotations.
- BC frames carry the registered COP-1 control UPID and are sent in the clear
  even on an SDLS-enabled VC. With one shared SDLS association on the VC, send
  secured expedited traffic after all preceding AD frames have been acknowledged.
  CCSDS 732.1-B-3 §6.5.2.2 explains how a later accepted expedited frame can move
  the replay window past an AD frame awaiting retransmission.

### Managed frame layouts

The TM, TC, AOS, and USLP frame constructors and their `decodingFunction`
factories accept immutable frame configurations. Use `TmFrameConfiguration` for
FECF and optional security lengths, `TcFrameConfiguration` to add the
per-VC segmentation policy, and `AosFrameConfiguration` for FHEC, Insert Zone,
data field type, OCF, FECF and optional security lengths. Zero security lengths
select a layout without security fields. The configurations carry wire layout
parameters, so an application can reuse the same instance across decoded frames.

### Frame-level reception

`TransferFrameReceiver<F>` accepts decoded TM, TC, AOS, or USLP frames. Use one
instance per frame type and physical link direction. Register a whole-frame
consumer for a spacecraft with `registerMasterChannel`, or register individual
VC consumers with `registerVirtualChannel`. A VC consumer can be an
`AbstractVirtualChannelReceiver<F>` for payload extraction. Registration on one
master channel is exclusive between those two modes.

The receiver checks frame validity and delivers any registered Insert Zone and
OCF indications before routing. Idle frames can still deliver those fields.
Insert Zone indications apply to AOS and USLP frames with an Insert Zone. OCF
indications apply to TM, AOS, and USLP frames with an OCF. Applications can
continue to use `VirtualChannelReceiverDemux` for routing by VC ID on a single
master channel.

### Common virtual-channel receiver

`AbstractVirtualChannelReceiver<F>` accepts decoded frames and manages
`IVirtualChannelReceiverOutput` subscriptions through `register` and `deregister`.
TM, TC, AOS, and USLP use the same frame and packet callbacks. The Space Packet
and Encapsulation Packet callbacks receive the starting frame, packet bytes,
and quality indicator. `VirtualChannelReceiverDemux` accepts receivers from either
family when routing a stream from one master channel. The Space Packet
receiver mapper and demux mapper also accept either receiver family.

`AbstractTmTcAosVirtualChannelReceiver` supplies TM, TC, and AOS sequencing and
extraction, including gap, user data, and bitstream callbacks where applicable.
`UslpVirtualChannelReceiver` implements USLP continuity and reassembly and
publishes complete and recoverable incomplete packets through the shared output interface.

### OCF
The eu.dariolucia.ccsds.tmtc.ocf package contains:
- Java objects to construct CLCW objects using a Builder pattern;
- Java objects to access the fields and contents of CLCW objects.

### Space packets
The eu.dariolucia.ccsds.tmtc.transport package contains:
- Java objects to construct Space Packet objects using a Builder pattern;
- Java objects to access the fields and contents of Space Packet objects.

### Coding
The eu.dariolucia.ccsds.tmtc.coding package implements the mechanisms to encode transfer frames to, and to read and decode transfer frames from, an underlying channel implementation.

It also provides a set of utility classes to exploit the Java Stream approach and the Java 9 Reactive Stream paradigm introduced in Java 9.

### Algorithms
The eu.dariolucia.ccsds.tmtc.algorithm package contains implementations of the CCSDS channel coding algorithms:
- Reed–Solomon encoding, error detection and error correction;
- CLTU encoder/decoder;
- CLTU and TM randomization;
- Frame Error Control Field computation;
- AOS Frame Header Error Control computation.

To enable error correction in a channel decoding pipeline, add
`ReedSolomonDecoder.withErrorCorrection(ReedSolomonAlgorithm.TM_255_223, interleavingDepth)`
after ASM removal and derandomization when those steps are applicable. For direct use, call
`ReedSolomonAlgorithm.correctFrame` for an interleaved frame or `correctCodeword` for one codeword.
The existing decoder constructors and `decodeFrame`/`decodeCodeword` methods retain their quick-look
and detection-only behavior.

Correction handles up to 16 erroneous byte symbols per RS(255,223) codeword or 8 per RS(255,239)
codeword, including errors in parity symbols. The limit applies independently to each interleaved
codeword. Restore any virtual fill before decoding. The correction methods leave the input unchanged
and return `null` if decoding fails. Beyond the correction limit, a corrupted codeword can be
decoded as a different valid codeword. Use the frame FECF when available for an independent check.

### COP-1
The eu.dariolucia.ccsds.tmtc.cop1 package contains the implementation of a FARM-1 and FOP-1(B) entities, as per CCSDS specification.

## Examples

In this section there are some examples on how to use the module objects in different situations. It is recommended to read the Javadoc, inspect the JUnit tests 
and check the examples provided in the eu.dariolucia.ccsds.examples module. 

### Read Space Packets from CADUs dumped in a file

Context: a file contains the dump of randomized CADUs (TM frames), with attached sync-marker, Reed-Solomon coding 223,255.
Objective: extract the space packets from the transfer frames.

    // First the channel reader: since we know the length of the CADU, we use a fixed length reader
    IChannelReader channelReader = new FixedLengthChannelReader(new FileInputStream(...),
            this.frameLength
            + TmAsmEncoder.DEFAULT_ATTACHED_SYNC_MARKER.length // CCSDS ASM (4 bytes) for RS encoding
            + this.frameLength/223 * 32); // RS 223/255 encoding

    // Then the channel decoder: functions are applied in order - first the sync word removal, then derandomization, then RS check
    TmFrameConfiguration tmLayout = new TmFrameConfiguration(this.useFecf);
    ChannelDecoder<TmTransferFrame> channelDecoder = ChannelDecoder.create(TmTransferFrame.decodingFunction(tmLayout));
    channelDecoder.addDecodingFunction(new TmAsmDecoder());
    channelDecoder.addDecodingFunction(new TmRandomizerDecoder());
    channelDecoder.addDecodingFunction(new ReedSolomonDecoder(ReedSolomonAlgorithm.TM_255_223, this.frameLength/223, true));
    channelDecoder.configure();
    
    // Then the virtual channel objects (from 0 to 7)
    TmVirtualChannelReceiver[] virtualChannels = new TmVirtualChannelReceiver[8];
    for(int i = 0; i < virtualChannels.length; ++i) {
        // Packet mode - i.e. packet extraction - requested
        virtualChannels[i] = new TmVirtualChannelReceiver(i, VirtualChannelAccessMode.PACKET, true);
    }
    
    // Then the object that routes the TM frame to the correct VC object
    VirtualChannelReceiverDemux masterChannelDemuxer = new VirtualChannelReceiverDemux(virtualChannels);
    
    // Now create a virtual channel receiver, which is called back when a new TM frame or space packet is received/decoded by a VC
    IVirtualChannelReceiverOutput vcOutput = ... ; // Your implementation of here, check Javadoc
    
    // Register the output to all VCs
    Arrays.stream(virtualChannels).forEach(vc -> vc.register(vcOutput));
    
    // Start reading and processing
    while(running) {
        // Read a frame
        byte[] data = channelReader.readNext();
        // Decode the frame
        TmTransferFrame frame = channelDecoder.apply(data);
        // Process the frame (vcOutput will be called accordingly)
        masterChannelDemuxer.processFrame(frame);
    }
    // That's it



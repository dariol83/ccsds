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

### USLP frame codec

`UslpTransferFrame` and `UslpTransferFrameBuilder` parse and build ordinary fixed- and
variable-length frames as specified by [CCSDS 732.1-B-3](https://ccsds.org/Pubs/732x1b3e1.pdf).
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

This phase covers the wire format and treats TFDZ contents as opaque. It leaves service
processing (including segmentation, reassembly and idle-pattern generation), COP, SDLS,
Annex D truncated frames, and channel acquisition to separate layers.

The shared transfer-frame getters `getSpacecraftId()`, `getDataFieldStart()` and
`getOcfStart()` now return `int`. `getVirtualChannelFrameCount()` returns `long`, with
USLP returning `-1` when the field is absent. Recompile downstream consumers against
the new signatures.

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
    ChannelDecoder<TmTransferFrame> channelDecoder = ChannelDecoder.create(TmTransferFrame.decodingFunction(this.useFecf));
    channelDecoder.addDecodingFunction(new TmAsmDecoder());
    channelDecoder.addDecodingFunction(new TmRandomizerDecoder());
    channelDecoder.addDecodingFunction(new ReedSolomonDecoder(ReedSolomonAlgorithm.TM_255_223, this.frameLength/223, true));
    channelDecoder.configure();
    
    // Then the virtual channel objects (from 0 to 7)
    TmReceiverVirtualChannel[] virtualChannels = new TmReceiverVirtualChannel[8];
    for(int i = 0; i < virtualChannels.length; ++i) {
        // Packet mode - i.e. packet extraction - requested
        virtualChannels[i] = new TmReceiverVirtualChannel(i, VirtualChannelAccessMode.PACKET, true);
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



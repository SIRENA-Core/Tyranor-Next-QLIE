pub mod api;
pub mod bitpack;
pub mod codec;
pub mod collect;
pub mod dct;
pub mod decinfo;
pub mod decint;
pub mod decode;
pub mod decoder;
pub mod dequant;
pub mod error;
pub mod fragment;
pub mod huffdec;
pub mod huffman;
pub mod idct;
pub mod info;
pub mod internal;
pub mod mathops;
pub mod packet;
pub mod public_api;
pub mod quant;
pub mod state;
pub mod vp31;

pub use api::{
    Packet, oc_theora_info2th_info, th_packet_isheader, th_packet_iskeyframe, th_version_number,
    th_version_string,
};
pub use codec::{
    Colorspace, Comment, HuffCode, ImgPlane, ImgPlaneRef, Info, LegacyTheoraInfo, OC_VENDOR_STRING,
    PixelFmt, QuantBase, QuantInfo, QuantRanges, TH_NDCT_TOKENS, TH_NHUFFMAN_TABLES,
    TH_PF_NFORMATS, TH_VERSION_MAJOR, TH_VERSION_MINOR, TH_VERSION_SUB, YCbCrBuffer, YCbCrRef,
};
pub use decinfo::{SetupInfo, th_decode_headerin, th_setup_free};
pub use decoder::{
    DecoderContext, TH_DECCTL_GET_PPLEVEL_MAX, TH_DECCTL_SET_BITS as TH_DECCTL_SET_TELEMETRY_BITS,
    TH_DECCTL_SET_GRANPOS, TH_DECCTL_SET_MBMODE as TH_DECCTL_SET_TELEMETRY_MBMODE,
    TH_DECCTL_SET_MV as TH_DECCTL_SET_TELEMETRY_MV, TH_DECCTL_SET_PPLEVEL,
    TH_DECCTL_SET_QI as TH_DECCTL_SET_TELEMETRY_QI, TH_DECCTL_SET_STRIPE_CB, th_decode_alloc,
    th_decode_ctl, th_decode_free, th_decode_packetin, th_decode_ycbcr_out, th_decode_ycbcr_ref,
    th_granule_frame, th_granule_time,
};
pub use error::{Result, TheoraError};
pub use info::{
    th_comment_add, th_comment_add_tag, th_comment_clear, th_comment_init, th_comment_query,
    th_comment_query_count, th_info_clear, th_info_init,
};
pub use packet::{OggPacket, PackWriter};
pub use public_api::{
    HeaderParser, HeaderStatus, ThComment, ThDecCtx, ThInfo, ThSetupInfo, TheoraComment,
    TheoraInfo, decoder_from_headers,
};

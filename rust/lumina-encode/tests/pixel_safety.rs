//! Public conversion paths: shared kernels under Miri, parallel dispatch in native tests.
use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_encode::yuv::{
    pack_nv12_into, rgba_to_nv12_with_matrix_into, rgba_to_yuv420_into, ColorMatrix, Nv12Frame,
    Yuv420Frame,
};

#[test]
fn conversion_validates_layouts_and_preserves_reusable_pixels() {
    for format in [PixelFormat::Rgba, PixelFormat::Bgra, PixelFormat::Nv12] {
        let (stride, length) = if format == PixelFormat::Nv12 {
            (8, 48)
        } else {
            (32, 128)
        };
        let mut frame = CapturedFrame::from_cpu_pixels(4, 4, stride, 1, vec![80; length], format);
        let mut yuv = Yuv420Frame::default();
        let mut nv12 = Nv12Frame::default();
        rgba_to_yuv420_into(&frame, ColorMatrix::Bt709, &mut yuv).unwrap();
        rgba_to_nv12_with_matrix_into(&frame, ColorMatrix::Bt709, &mut nv12).unwrap();
        let mut packed = Vec::new();
        pack_nv12_into(&nv12, &mut packed).unwrap();
        assert_eq!(
            packed,
            [nv12.y_plane.as_slice(), nv12.uv_plane.as_slice()].concat()
        );
        let valid_packed = packed.clone();
        let mut malformed = nv12.clone();
        malformed.uv_plane.pop();
        assert!(pack_nv12_into(&malformed, &mut packed).is_err());
        assert_eq!(packed, valid_packed);
        let previous = (
            yuv.y_plane.clone(),
            yuv.u_plane.clone(),
            yuv.v_plane.clone(),
            nv12.y_plane.clone(),
            nv12.uv_plane.clone(),
        );
        frame.data.pop();
        assert!(rgba_to_yuv420_into(&frame, ColorMatrix::Bt709, &mut yuv).is_err());
        assert!(rgba_to_nv12_with_matrix_into(&frame, ColorMatrix::Bt709, &mut nv12).is_err());
        assert_eq!(
            (
                &yuv.y_plane,
                &yuv.u_plane,
                &yuv.v_plane,
                &nv12.y_plane,
                &nv12.uv_plane
            ),
            (
                &previous.0,
                &previous.1,
                &previous.2,
                &previous.3,
                &previous.4
            )
        );
        frame.width = 0;
        assert!(rgba_to_yuv420_into(&frame, ColorMatrix::Bt709, &mut yuv).is_err());
    }
    let separate_strides = Nv12Frame {
        width: 4,
        height: 4,
        y_stride: 8,
        uv_stride: 4,
        y_plane: vec![12; 32],
        uv_plane: vec![34; 8],
    };
    let mut packed = Vec::new();
    pack_nv12_into(&separate_strides, &mut packed).unwrap();
    assert_eq!(packed, [vec![12; 32], vec![34; 8]].concat());
}

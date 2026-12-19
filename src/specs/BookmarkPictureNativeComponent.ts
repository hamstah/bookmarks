import {codegenNativeComponent, type CodegenTypes, type ViewProps} from 'react-native';

interface NativeProps extends ViewProps {
  src: string;
  onPictureSize?: CodegenTypes.DirectEventHandler<Readonly<{ratio: CodegenTypes.Double}>>;
}

export default codegenNativeComponent<NativeProps>('BookmarkPicture');

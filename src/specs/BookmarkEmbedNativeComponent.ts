import {codegenNativeComponent, type ViewProps} from 'react-native';

interface NativeProps extends ViewProps {
  src: string;
}

export default codegenNativeComponent<NativeProps>('BookmarkEmbed');

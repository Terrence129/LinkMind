import {PreviewImage} from './PreviewImage';
import {useState} from 'react';
import {Icon} from './WorkspaceControls';

export type Face = {name: string; avatar?: string | null};

function Photo({face, group, preview}: {face: Face; group?: boolean; preview:boolean}) {
    const [failed, setFailed] = useState<string>();
    const {name, avatar} = face;
    const src=avatar && '/api/channel/avatars/'+encodeURIComponent(avatar);
    return <span className="channel-photo">
        {group ? <Icon name="group"/> : Array.from(name)[0] || <Icon name="person"/>}
        {avatar && src && failed!==avatar && (preview
            ? <PreviewImage src={src} alt={name+'头像'} onError={() => setFailed(avatar)}/>
            : <img alt="" loading="lazy" decoding="async" src={src} onError={() => setFailed(avatar)}/>)}
    </span>;
}

export function ChannelAvatar({faces, group = false, preview=false}: {faces: Face[]; group?: boolean; preview?:boolean}) {
    const mosaic = group && faces.length > 1;
    return <span className={'channel-avatar' + (group ? ' group' : '') + (mosaic ? ' mosaic' : '')} aria-hidden={!preview}>
        {faces.map((face, i) => <Photo preview={preview} key={face.avatar ?? i} face={face} group={group && !mosaic}/>)}
    </span>;
}

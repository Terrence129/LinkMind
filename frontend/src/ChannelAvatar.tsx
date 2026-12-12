import {useState} from 'react';
import {Icon} from './WorkspaceControls';

export type Face = {name: string; avatar?: string | null};

function Photo({face, group}: {face: Face; group?: boolean}) {
    const [failed, setFailed] = useState<string>();
    const {name, avatar} = face;
    return <span className="channel-photo">
        {group ? <Icon name="group"/> : Array.from(name)[0] || <Icon name="person"/>}
        {avatar && failed !== avatar && <img alt="" loading="lazy" decoding="async"
            src={'/api/channel/avatars/' + encodeURIComponent(avatar)} onError={() => setFailed(avatar)}/>}
    </span>;
}

export function ChannelAvatar({faces, group = false}: {faces: Face[]; group?: boolean}) {
    const mosaic = group && faces.length > 1;
    return <span className={'channel-avatar' + (group ? ' group' : '') + (mosaic ? ' mosaic' : '')} aria-hidden="true">
        {faces.map((face, i) => <Photo key={face.avatar ?? i} face={face} group={group && !mosaic}/>)}
    </span>;
}

import {registry} from '@jahia/ui-extender';
import {Bug} from '@jahia/moonstone';
import {ClamavFilterAdmin} from './ClamavFilter';
import React from 'react';

export default function registerAdminRoute() {
    registry.add('adminRoute', 'clamavFilter', {
        targets: ['administration-server-systemHealth:10'],
        requiredPermission: 'clamavAdmin',
        icon: <Bug/>,
        label: 'clamav-filter:label.menu_entry',
        isSelectable: true,
        render: () => React.createElement(ClamavFilterAdmin)
    });
}
